"""A12. Run against disposable MySQL/MinIO with LEGACY_DOC_JAR pointing at 56e9ceb."""

import base64
import hashlib
import hmac
import io
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time
from contextlib import contextmanager
from urllib.request import Request, urlopen
import uuid

import migrate as m


def jwt(user_id):
    def encode(raw):
        return base64.urlsafe_b64encode(raw).rstrip(b"=")

    secret = os.environ["OMNIDOC_JWT_SECRET"].encode()
    head = encode(b'{"alg":"HS256","typ":"JWT"}')
    body = encode(
        json.dumps(dict(userId=user_id, username="qa", role="user", exp=int(time.time()) + 1800)).encode()
    )
    message = head + b"." + body
    return (message + b"." + encode(hmac.new(secret, message, hashlib.sha256).digest())).decode()


def call(base, token, method, path, data=None):
    payload = None if data is None else json.dumps(data).encode()
    request = Request(
        base + "/api/documents" + path,
        data=payload,
        method=method,
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
    )
    with urlopen(request, timeout=15) as res:
        reply = json.load(res)
        if reply["code"] != 200:
            raise AssertionError((method, path, res.status, reply))
        return reply["data"]


@contextmanager
def service(database, jar=None, offline_store=False):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    env = dict(
        os.environ,
        SERVER_PORT=str(port),
        MYSQL_DATABASE=database,
        MYSQL_USERNAME=os.environ["MYSQL_USER"],
        SPRING_DATASOURCE_URL=f"jdbc:mysql://{os.environ['MYSQL_HOST']}:{os.environ['MYSQL_PORT']}/{database}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
        MINIO_ENDPOINT=("https://" if os.getenv("MINIO_TLS", "true") == "true" else "http://")
        + os.environ["MINIO_ENDPOINT"],
        SPRING_CLOUD_NACOS_DISCOVERY_ENABLED="false",
        SPRING_CLOUD_NACOS_CONFIG_ENABLED="false",
        SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP="false",
        RABBITMQ_PASSWORD="qa",
        REDIS_PASSWORD="qa",
    )
    log = Path(tempfile.gettempdir()) / f"{database}-{port}.log"
    if offline_store:
        env["MINIO_ENDPOINT"] = "http://127.0.0.1:1"
    with log.open("w", encoding="utf8") as out:
        process = subprocess.Popen(
            [os.getenv("QA_JAVA", "java"), "-jar", jar or os.environ["LEGACY_DOC_JAR"]],
            env=env,
            stdout=out,
            stderr=subprocess.STDOUT,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        try:
            base = f"http://127.0.0.1:{port}"
            for _ in range(180):
                if process.poll() is not None:
                    raise RuntimeError(f"old service failed: {log}")
                if "Started DocumentServiceApplication" in log.read_text(encoding="utf8", errors="replace"):
                    with m.connect() as check, check.cursor() as cursor:
                        if m.table_exists(cursor, "document_annotation"):
                            break
                time.sleep(1)
            else:
                raise TimeoutError(str(log))
            print(f"service ready port={port} database={database} log={log}", flush=True)
            yield base
        finally:
            process.terminate()
            process.wait(timeout=30)


def verify_old_service(dbname, token, did, expected):
    with service(dbname) as base:
        initial = call(base, token, "GET", "/" + did)
        assert initial["content"] == expected, initial
        result = call(base, token, "PUT", "/" + did, {"content": expected + "-old-save"})
        observed = call(base, token, "GET", "/" + did)
        assert observed["version"] == result["version"] == initial["version"] + 1
        assert observed["content"] == expected + "-old-save"
        print(f"old HTTP GET/PUT/GET passed version={initial['version']}->{observed['version']}", flush=True)


def main():
    suffix = uuid.uuid4().hex[:10]
    uid = int(suffix, 16)
    token = jwt(uid)
    database = "migration_http_" + suffix
    os.environ["MYSQL_DATABASE"] = "mysql"
    with m.connect() as admin, admin.cursor() as cur:
        cur.execute(f"CREATE DATABASE {database} CHARACTER SET utf8mb4")
    os.environ["MYSQL_DATABASE"] = database
    s = m.store()
    with service(database) as base:
        created = call(base, token, "POST", "", {"title": "A12"})
        did = created["id"]
    # The old create-without-file path saves a known empty V1 and no MinIO object.
    bucket = "user-" + str(uid)
    s.make_bucket(bucket)
    s.put_object(bucket, f"document-content/{did}.txt", io.BytesIO(b""), 0)
    with m.connect() as db, db.cursor() as c:
        m.migrate(db, c, s, set(), True)
        m.rollback(c)
    verify_old_service(database, token, did, "")
    with m.connect() as db, db.cursor() as c:
        m.migrate(db, c, s, set(), True)
        with service(database, os.environ["UPDATED_DOC_JAR"], offline_store=True) as base:
            path = "/" + did
            assert call(base, token, "GET", path)["content"] == "-old-save"
            new = call(base, token, "PUT", "/" + did, {"baseVersion": 2, "content": "v3-after-cutover"})
            assert new["version"] == 3
            restored = call(base, token, "POST", path + "/restore/1", {"baseVersion": 3})
            assert restored["version"] == 4 and restored["content"] == ""
            assert call(base, token, "GET", path)["content"] == ""
            assert (
                call(base, token, "POST", path + "/restore/3", {"baseVersion": 4})["content"]
                == "v3-after-cutover"
            )
            print("A09 MinIO endpoint unavailable GET V2 / PUT V3 / restore V1->V4 / restore V3->V5 passed")
        try:
            m.rollback(c)
        except ValueError as exc:
            assert "post-cutover" in str(exc)
        else:
            raise AssertionError("rollback discarded V3")
        clone = database + "_clone"
        c.execute(f"CREATE DATABASE {clone} CHARACTER SET utf8mb4")
        for record in m.rows(c, "SHOW TABLES"):
            table = next(iter(record.values()))
            c.execute(f"CREATE TABLE {clone}.`{table}` LIKE `{table}`")
            c.execute(f"INSERT INTO {clone}.`{table}` SELECT * FROM `{table}`")
        os.environ["MYSQL_DATABASE"] = clone
        with m.connect() as copy, copy.cursor() as cc:
            assert m.table_digest(cc, m.LIVE) == m.table_digest(c, m.LIVE)
            copy_bucket = bucket + "-clone"
            cc.execute("UPDATE document SET bucket_name=%s", (copy_bucket,))
            cc.execute("UPDATE document_access SET bucket_name=%s", (copy_bucket,))
            m.downgrade_clone(cc, s)
            assert m.table_digest(cc, m.LIVE) == m.table_digest(c, m.LIVE)
        verify_old_service(clone, token, did, "v3-after-cutover")
        assert m.read_object(s, m.rows(c, "SELECT * FROM document")[0], set()) == "-old-save"
    print(f"A12 both recoveries passed database={database} clone={clone}")


if __name__ == "__main__":
    main()
