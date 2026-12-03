"""Offline version-table migration. See README for the maintenance and backup procedure."""

import argparse
import hashlib
import io
import json
import os
import uuid

import pymysql
from minio import Minio
from minio.error import S3Error
from pymysql.cursors import DictCursor

LIMIT = 1024 * 1024
STAGE = "od_version_v2_stage"
ARCHIVE = "od_version_v1_archive"
META = "od_version_cutover"
LIVE = "document_version"
SNAPSHOT = ("title", "content", "summary", "keywords")
FIELDS = (
    "id",
    "document_id",
    "version_number",
    *SNAPSHOT,
    "change_log",
    "created_by",
    "create_time",
    "restored_from_version",
)


def connect():
    return pymysql.connect(
        host=os.environ["MYSQL_HOST"],
        port=int(os.getenv("MYSQL_PORT", "3306")),
        user=os.environ["MYSQL_USER"],
        password=os.environ["MYSQL_PASSWORD"],
        database=os.environ["MYSQL_DATABASE"],
        charset="utf8mb4",
        cursorclass=DictCursor,
        autocommit=True,
    )


def store():
    return Minio(
        os.environ["MINIO_ENDPOINT"],
        os.environ["MINIO_ACCESS_KEY"],
        os.environ["MINIO_SECRET_KEY"],
        secure=os.getenv("MINIO_TLS", "true").lower() == "true",
    )


def rows(cur, sql, params=()):
    cur.execute(sql, params)
    return cur.fetchall()


def table_exists(cur, table):
    return bool(
        rows(
            cur,
            "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name=%s",
            (table,),
        )
    )


def location(doc):
    bucket = doc["bucket_name"] or (f"user-{doc['user_id']}" if doc["user_id"] is not None else None)
    if not bucket:
        raise ValueError("unknown-bucket")
    return bucket, f"document-content/{doc['id']}.txt"


def read_object(objects, doc, reviewed_empty):
    try:
        response = objects.get_object(*location(doc))
    except S3Error as error:
        if error.code == "NoSuchKey" and doc["id"] in reviewed_empty:
            return ""
        raise ValueError(f"object-{error.code}") from error
    try:
        body = response.read(LIMIT + 1)
        if len(body) > LIMIT:
            raise ValueError("oversize-object")
        return body.decode("utf8")
    finally:
        response.close()
        response.release_conn()


def fingerprint(value):
    return hashlib.sha256(value.encode("utf8")).hexdigest()


def plan_document(doc, history, body):
    if doc["version"] is None or doc["version"] < 1:
        raise ValueError("invalid-head")
    if doc["content"] is not None and doc["content"] != body:
        raise ValueError("legacy-content-disagrees")
    chosen = {}
    for item in history:
        v = item["version_number"]
        if v < 1 or v > doc["version"]:
            raise ValueError("invalid-history-number")
        if item["content"] is None or len(item["content"].encode("utf8")) > LIMIT:
            raise ValueError(f"null-or-oversize-history v{v}")
        if v in chosen and any(chosen[v][key] != item[key] for key in SNAPSHOT):
            raise ValueError(f"ambiguous-duplicate v{v}")
        chosen.setdefault(v, item)
    head = doc["version"]
    if head in chosen:
        if any(chosen[head][key] != (body if key == "content" else doc[key]) for key in SNAPSHOT):
            raise ValueError("current-history-disagrees")
    else:
        chosen[head] = dict(
            id=uuid.uuid5(uuid.NAMESPACE_URL, f"omnidoc/{doc['id']}/{head}").hex,
            document_id=doc["id"],
            version_number=head,
            title=doc["title"],
            content=body,
            summary=doc["summary"],
            keywords=doc["keywords"],
            change_log="迁移当前版本",
            created_by=None,
            create_time=doc["update_time"],
        )
    return list(chosen.values())


def table_digest(cur, table):
    # Stream pages; include identity and every stored value (timestamps, notes, nullable fields).
    digest = hashlib.sha256()
    for batch in batches(cur, table):
        for record in batch:
            digest.update(json.dumps(record, default=str, sort_keys=True).encode() + b"\n")
    return digest.hexdigest()


def batches(cur, table, fields="*"):
    after = None
    while True:
        condition = "" if after is None else "WHERE id > %s"
        page = rows(
            cur,
            f"SELECT {fields} FROM {table} {condition} ORDER BY id LIMIT 32",
            () if after is None else (after,),
        )
        if not page:
            return
        yield page
        after = page[-1]["id"]


def create_stage(cur):
    if not table_exists(cur, STAGE):
        cur.execute(f"CREATE TABLE {STAGE} LIKE {LIVE}")
    if not rows(cur, f"SHOW COLUMNS FROM {STAGE} LIKE 'restored_from_version'"):
        cur.execute(
            f"ALTER TABLE {STAGE} MODIFY content MEDIUMTEXT NOT NULL, "
            "ADD restored_from_version INT NULL, "
            "ADD UNIQUE KEY uk_document_version(document_id,version_number)"
        )
    cur.execute(
        f"CREATE TABLE IF NOT EXISTS {META} "
        "(id INT PRIMARY KEY, documents CHAR(64), versions CHAR(64)) ENGINE=InnoDB"
    )


def migrate(db, cur, objects, reviewed_empty, apply):
    if table_exists(cur, ARCHIVE):
        if not (
            table_exists(cur, META)
            and rows(cur, f"SHOW INDEX FROM {LIVE} WHERE Key_name='uk_document_version' AND Non_unique=0")
        ):
            raise ValueError("archive exists but cutover schema is not active")
        print("already migrated; archived rows retained")
        return
    if rows(cur, f"SHOW COLUMNS FROM {LIVE} LIKE 'restored_from_version'"):
        raise ValueError("expected legacy source schema")
    if apply:
        # CREATE TABLE LIKE does not reproduce triggers or foreign keys. Refuse an unfamiliar source.
        columns = {row["Field"] for row in rows(cur, f"SHOW COLUMNS FROM {LIVE}")}
        if columns != set(FIELDS) - {"restored_from_version"}:
            raise ValueError("nonstandard history columns; review migration mapping")
        dependencies = rows(
            cur,
            """
            SELECT 1 FROM information_schema.triggers WHERE event_object_schema=DATABASE()
              AND event_object_table='document_version'
            UNION ALL SELECT 1 FROM information_schema.key_column_usage WHERE referenced_table_name IS NOT NULL
              AND ((table_schema=DATABASE() AND table_name='document_version') OR
                   (referenced_table_schema=DATABASE() AND referenced_table_name='document_version')) LIMIT 1
        """,
        )
        if dependencies:
            raise ValueError("history has custom triggers or foreign keys; review before cutover")
        if not rows(
            cur,
            "SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND "
            "table_name='document_version' AND column_name='content' AND character_set_name='utf8mb4'",
        ):
            raise ValueError("legacy snapshot content charset requires review")
    if apply:
        create_stage(cur)
    issues = 0
    orphan = rows(
        cur,
        f"SELECT COUNT(*) AS n FROM {LIVE} h LEFT JOIN document d ON d.id=h.document_id WHERE d.id IS NULL",
    )[0]["n"]
    if orphan:
        print(f"orphan history rows={orphan}")
        issues += orphan
    for page in batches(cur, "document"):
        for doc in page:
            did = doc["id"]
            history = rows(
                cur, f"SELECT * FROM {LIVE} WHERE document_id=%s ORDER BY version_number,id", (did,)
            )
            try:
                body = read_object(objects, doc, reviewed_empty)
                result = plan_document(doc, history, body)
            except (ValueError, OSError) as error:
                issues += 1
                print(f"review document={did} reason={error}")
                continue
            print(
                f"document={did} bytes={len(body.encode('utf8'))} sha256={fingerprint(body)} "
                f"sourceRows={len(history)} retained={len(result)} missingVersions={doc['version'] - len(result)}"
            )
            if apply:
                # Each document is a checkpoint. Replay replaces its stage rows only.
                db.begin()
                cur.execute(f"DELETE FROM {STAGE} WHERE document_id=%s", (did,))
                cur.executemany(
                    f"INSERT INTO {STAGE} ({','.join(FIELDS)}) VALUES ({','.join(['%s'] * len(FIELDS))})",
                    [tuple(item.get(k) for k in FIELDS) for item in result],
                )
                db.commit()
    if issues:
        raise ValueError(f"{issues} unresolved issues; original version table remains active")
    if apply:
        cur.execute(f"DELETE s FROM {STAGE} s LEFT JOIN document d ON s.document_id=d.id WHERE d.id IS NULL")
        cur.execute(
            f"REPLACE INTO {META} VALUES (1,%s,%s)", (table_digest(cur, "document"), table_digest(cur, STAGE))
        )
        cur.execute(f"RENAME TABLE {LIVE} TO {ARCHIVE}, {STAGE} TO {LIVE}")


def rollback(cur):
    state = rows(cur, f"SELECT * FROM {META} WHERE id=1")[0]
    if state["documents"] != table_digest(cur, "document") or state["versions"] != table_digest(cur, LIVE):
        raise ValueError(
            "post-cutover writes detected; export and run downgrade-clone on a restored isolated copy"
        )
    cur.execute(f"RENAME TABLE {LIVE} TO {STAGE}, {ARCHIVE} TO {LIVE}")


def downgrade_clone(cur, objects):
    # On a restored DB and object-store COPY only. Keep every accepted post-cutover version.
    for page in batches(cur, "document"):
        for doc in page:
            if doc["status"] == "deleted":
                continue
            head = rows(
                cur,
                f"SELECT content FROM {LIVE} WHERE document_id=%s AND version_number=%s",
                (doc["id"], doc["version"]),
            )
            if len(head) != 1:
                raise ValueError(f"missing current snapshot: {doc['id']}")
            bucket, key = location(doc)
            if not objects.bucket_exists(bucket):
                objects.make_bucket(bucket)
            content = head[0]["content"].encode("utf8")
            objects.put_object(
                bucket, key, io.BytesIO(content), len(content), content_type="text/plain; charset=utf-8"
            )
            if read_object(objects, doc, set()).encode("utf8") != content:
                raise ValueError(f"object verification failed: {doc['id']}")
    if rows(cur, f"SHOW INDEX FROM {LIVE} WHERE Key_name='uk_document_version'"):
        cur.execute(f"ALTER TABLE {LIVE} DROP INDEX uk_document_version, MODIFY content MEDIUMTEXT NULL")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["scan", "apply", "rollback", "downgrade-clone"])
    parser.add_argument(
        "--reviewed-empty",
        action="append",
        default=[],
        metavar="DOC_ID",
        help="operator-confirmed empty document whose bucket exists but object is absent",
    )
    parser.add_argument("--confirm-database", help="required for writes; action requires a frozen database")
    parser.add_argument("--confirm-cloned-store", help="downgrade only; isolated restored MinIO endpoint")
    args = parser.parse_args()
    if args.action != "scan" and args.confirm_database != os.environ["MYSQL_DATABASE"]:
        parser.error("supply --confirm-database matching MYSQL_DATABASE")
    if args.action == "downgrade-clone" and args.confirm_cloned_store != os.environ["MINIO_ENDPOINT"]:
        parser.error("supply --confirm-cloned-store matching the isolated MINIO_ENDPOINT")
    with connect() as db, db.cursor() as cur:
        if (
            args.action != "scan"
            and not rows(cur, "SELECT GET_LOCK(CONCAT('od-ver-', MD5(DATABASE())),0) held")[0]["held"]
        ):
            raise ValueError("another migration holds the database lock")
        if args.action in ("scan", "apply"):
            migrate(db, cur, store(), set(args.reviewed_empty), args.action == "apply")
        elif args.action == "rollback":
            rollback(cur)
        else:
            downgrade_clone(cur, store())


if __name__ == "__main__":
    main()
