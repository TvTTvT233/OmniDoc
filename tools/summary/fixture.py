"""Local synthetic QA fixture. Run from the repository root with an isolated compose project."""
import base64
import hashlib
import hmac
import json
import os
import re
import subprocess
import threading
import time
import uuid
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path("target/summary-qa")
ROOT.mkdir(parents=True, exist_ok=True)
KEY = "synthetic-summary-auth-for-local-test-only"
RUN = uuid.uuid4().hex[:10]
calls = Counter()
actions = {}
lock = threading.Lock()


def compose(*args, input=None):
    return subprocess.check_output(["docker", "compose", "-f", "tools/summary/compose.yml", *args],
                                   input=input, text=True, encoding="utf-8").strip()


def sql(statement):
    return compose("exec", "-T", "-e", "MYSQL_PWD=synthetic", "mysql", "mysql", "-uroot",
                   "-N", "-B", "summary_qa", input=statement)


class Model(BaseHTTPRequestHandler):
    def do_POST(self):
        if self.headers.get("Transfer-Encoding") == "chunked":
            body = bytearray()
            while True:
                size = int(self.rfile.readline().strip(), 16)
                if not size:
                    self.rfile.readline()
                    break
                body.extend(self.rfile.read(size))
                self.rfile.readline()
        else:
            body = self.rfile.read(int(self.headers["Content-Length"]))
        prompt = json.loads(body)["messages"][0]["content"]
        match = re.search(r"QA-[A-Za-z0-9_-]+", prompt)
        tag = match.group() if match else "other"
        with lock:
            calls[tag] += 1
            n = calls[tag]
        status = actions.get(tag, lambda _: 200)(n)
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(json.dumps({"choices": [{"message": {"content": f"generated-{n}"}}]}).encode())
        except (ConnectionResetError, BrokenPipeError):
            pass  # An intentional worker kill can close this socket before the response.

    def log_message(self, *args):
        pass


def start_model():
    server = ThreadingHTTPServer(("127.0.0.1", 34800), Model)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def token(user, role):
    def encode(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=")
    parts = [encode(json.dumps(obj).encode()) for obj in
             ({"alg": "HS256"}, {"userId": user, "role": role, "exp": int(time.time()) + 3600})]
    raw = b".".join(parts)
    return (raw + b"." + encode(hmac.digest(KEY.encode(), raw, hashlib.sha256))).decode()


def http(path, data=None, key=None, user=1, role="user", port=34803):
    headers = {"Authorization": "Bearer " + token(user, role), "Content-Type": "application/json"}
    if key is not None:
        headers["Idempotency-Key"] = key
    req = Request(f"http://127.0.0.1:{port}/api/ai/async/" + path, headers=headers,
                  data=None if data is None else json.dumps(data).encode())
    try:
        response = urlopen(req, timeout=25)
    except HTTPError as exc:
        response = exc
    with response:
        body = json.load(response)
        observation = {"method": req.get_method(), "path": path, "key": key, "user": user,
                       "role": role, "port": port, "http": response.status, "response": body}
        with lock, (ROOT / (RUN + "-http.jsonl")).open("a", encoding="utf-8") as trace:
            trace.write(json.dumps(observation, ensure_ascii=False) + "\n")
        return response.status, body


def app_env(port=34803, **settings):
    return dict(os.environ, SERVER_PORT=str(port), MYSQL_USERNAME="root", MYSQL_PASSWORD="synthetic",
               SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:34306/summary_qa?allowPublicKeyRetrieval=true&useSSL=false",
               REDIS_HOST="127.0.0.1", REDIS_PASSWORD="", SPRING_DATA_REDIS_PORT="34379",
               RABBITMQ_HOST="127.0.0.1", SPRING_RABBITMQ_PORT="34672", RABBITMQ_USERNAME="guest",
               RABBITMQ_PASSWORD="guest", OPENAI_BASE_URL="http://127.0.0.1:34800/v1",
               OPENAI_API_KEY="fixture", DASHSCOPE_API_KEY="fixture", MINIO_ACCESS_KEY="fixture",
               MINIO_SECRET_KEY="fixture-secret", MINIO_ENDPOINT="http://127.0.0.1:34900",
               OMNIDOC_JWT_SECRET=KEY, SPRING_CLOUD_NACOS_DISCOVERY_ENABLED="false",
               SPRING_CLOUD_NACOS_CONFIG_ENABLED="false", **settings)


def start_app(port=34803, **settings):
    env = app_env(port, **settings)
    java = str(Path(env["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in env else "java"
    jar = next(Path("ai-service/target").glob("ai-service-*.jar"))
    log = ROOT / f"{RUN}-{port}-{time.time_ns()}.log"
    with log.open("wb") as out:
        proc = subprocess.Popen([java, "-Xmx320m", "-jar", str(jar)], stdout=out, stderr=out, env=env)
    try:
        for _ in range(180):
            if proc.poll() is not None:
                raise RuntimeError(f"startup failed: {log}")
            try:
                http("jobs/probe", port=port)
                return proc
            except (URLError, OSError):
                time.sleep(1)
        raise TimeoutError(str(log))
    except BaseException:
        stop(proc)
        raise


def stop(proc):
    if proc.poll() is None:
        proc.kill()
    proc.wait()


def wait_result(job):
    for _ in range(300):
        data = http("jobs/" + job)[1]["data"]
        if data["status"] in ("success", "failed"):
            return data
        time.sleep(.5)
    raise TimeoutError(job)


if __name__ == "__main__":
    start_model()
    proc = start_app()
    try:
        tag = "QA-" + RUN
        def submit():
            return http("summarize", {"content": tag, "maxLength": 200}, RUN)
        before = int(compose("exec", "-T", "redis", "redis-cli", "-n", "1", "eval",
                             "return #redis.call('keys','ai:async:job:*')", "0"))
        replies = [submit(), submit()]
        jobs = [wait_result(r[1]["data"]["jobId"]) for r in replies]
        compose("stop", "rabbit")
        failed = submit()
        keys = compose("exec", "-T", "redis", "redis-cli", "-n", "1", "keys", "ai:async:job:*").splitlines()
        print(json.dumps(dict(run=RUN, http=replies, states=jobs, failed=failed,
                              redisJobs=len(keys)-before, modelCalls=calls[tag]), ensure_ascii=True))
    finally:
        stop(proc)
        compose("start", "rabbit")
