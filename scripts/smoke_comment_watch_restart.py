"""Verify comment-watch approval recovery across two launches of the business jar.

Requires Python 3.10+, Java 17+, Docker, and the repository's business jar.
Dependencies run in temporary containers with loopback ports. Only synthetic
accounts and comments are used, and model calls are disabled.
"""
import argparse
import base64
import contextlib
import hashlib
import json
import os
import secrets
import socket
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
REPLY = "谢谢支持，期待下次再见！"


def wait_for(check, description, seconds=55, process=None):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if process is not None and process.poll() is not None:
            raise RuntimeError(f"Business process exited early ({process.returncode})")
        try:
            if result := check():
                return result
        except (urllib.error.URLError, TimeoutError):
            pass
        time.sleep(0.5)
    raise RuntimeError(f"Timed out waiting for {description}")


def request(base, method, path, data=None, token=None):
    headers = {"Content-Type": "application/json; charset=utf-8"}
    if token:
        headers["Authorization"] = token
    payload = None if data is None else json.dumps(data, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(base + path, data=payload, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=5) as response:
        return json.load(response)


def api(base, method, path, data=None, token=None, code=200):
    response = request(base, method, path, data, token)
    if response.get("code") != code:
        raise AssertionError(f"{method} {path} returned code {response.get('code')}, expected {code}")
    return response.get("data")


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=60, **kwargs)


def container(stack, label, image, port, options=(), command=(), env=None):
    name = f"echoframe-watch-{label}-{secrets.token_hex(4)}"
    started = docker("run", "--detach", "--rm", "--pull=never", "--name", name,
                     "--publish", f"127.0.0.1::{port}", *options, image, *command, env=env)
    if started.returncode:
        raise RuntimeError(f"Could not start {label}: {started.stderr.strip()}")
    stack.callback(docker, "rm", "-f", "-v", name)
    binding = docker("port", name, f"{port}/tcp", check=True).stdout.strip()
    return name, int(binding.rsplit(":", 1)[1])


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=10)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    password, account_password = secrets.token_hex(24), secrets.token_hex(16)
    db_env = os.environ | {"MYSQL_ROOT_PASSWORD": password, "MYSQL_PWD": password}
    logs = ROOT / "var"
    logs.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="watch-restart-", dir=logs) as directory, contextlib.ExitStack() as stack:
        mysql, mysql_port = container(stack, "mysql", "mysql:8.4", 3306,
                                      options=("-e", "MYSQL_ROOT_PASSWORD", "-e", "MYSQL_DATABASE=watch_restart"),
                                      command=("--default-time-zone=+00:00",), env=db_env)
        _, redis_port = container(stack, "redis", "redis:7.4", 6379)
        _, search_port = container(stack, "search", "docker.elastic.co/elasticsearch/elasticsearch:8.18.1", 9200,
                                   options=("-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                                            "-e", "ES_JAVA_OPTS=-Xms256m -Xmx256m -XX:ActiveProcessorCount=2"))
        _, rocket_port = container(stack, "rocket", "apache/rocketmq:4.9.7", 9876,
                                   options=("-e", "JAVA_OPT_EXT=-Xms64m -Xmx128m -Xmn32m -XX:ActiveProcessorCount=2"),
                                   command=("sh", "mqnamesrv"))

        def sql(statement, check=True):
            result = docker("exec", "-i", "-e", "MYSQL_PWD", mysql, "mysql", "--user=root",
                            "--default-character-set=utf8mb4", "--batch", "--skip-column-names", "watch_restart",
                            input=statement, env=db_env, check=check)
            return result.stdout.strip() if check else result.returncode == 0

        wait_for(lambda: sql("SELECT 1", check=False), "MySQL")
        sql((ROOT / "deploy/site/business-schema.sql").read_text(encoding="utf-8"))
        legacy = hashlib.md5(("TianMu" + account_password).encode()).hexdigest()
        sql(f"""
            INSERT INTO user(user_id,email,password,nickname) VALUES
                (1,'creator@example.com','{legacy}','creator'),
                (2,'viewer@example.com','{legacy}','viewer');
            INSERT INTO user_stats(user_id) VALUES(1),(2);
            INSERT INTO video(video_id,user_id,title,status) VALUES(10,1,'Restart fixture',2);
            INSERT INTO video_stats(video_id) VALUES(10);
        """)
        search = f"http://127.0.0.1:{search_port}"
        wait_for(lambda: request(search, "GET", "/"), "Elasticsearch")
        # The smoke test uses no search. Pre-create the two indexes so the
        # standard Elasticsearch image does not need the production IK plugin.
        for index in ("video", "user"):
            request(search, "PUT", "/" + index, {"settings": {"number_of_replicas": 0}})

        port = free_port()
        base = f"http://127.0.0.1:{port}/api"
        environment = {key: value for key, value in os.environ.items() if not key.upper().startswith(
            ("TIANMU_", "SPRING_", "AGENT_", "JWT_", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"))}
        environment.update(
            TIANMU_JDBC_URL=f"jdbc:mysql://127.0.0.1:{mysql_port}/watch_restart?allowPublicKeyRetrieval=true&sslMode=DISABLED",
            TIANMU_DB_USER="root", TIANMU_DB_PASSWORD=password,
            TIANMU_REDIS_PORT=str(redis_port), TIANMU_ES_URL=search,
            TIANMU_ROCKETMQ_NAMESERVER=f"127.0.0.1:{rocket_port}", TIANMU_CANAL_PORT=str(free_port()),
            TIANMU_MINIO_ACCESS_KEY=secrets.token_hex(10),
            TIANMU_MINIO_SECRET_KEY=secrets.token_hex(16),
            TIANMU_SERVER_PORT=str(port), TIANMU_NETTY_PORT=str(free_port()),
            TIANMU_COMMENT_WATCH_ENABLED="true",
            JWT_SECRET_BASE64=base64.b64encode(secrets.token_bytes(32)).decode(),
        )
        starts = []

        def launch(label):
            log_path = Path(directory) / (label + ".log")
            starts.append(log_path)
            with log_path.open("wb") as log:
                flags = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
                process = subprocess.Popen(
                    [args.java, "-XX:ActiveProcessorCount=2", "-Xmx512m", "-Dfile.encoding=UTF-8",
                     "-jar", str(jar)], cwd=directory, env=environment, stdout=log, stderr=subprocess.STDOUT, **flags)
            stack.callback(stop, process)
            wait_for(lambda: api(base, "GET", "/video/comment/list?videoId=10") is not None,
                     label, process=process)
            return process

        try:
            first = launch("before-restart")
            tokens = {
                role: api(base, "POST", "/user/loginPassword",
                          {"account": role + "@example.com", "password": account_password})["token"]
                for role in ("creator", "viewer")
            }
            watch = "/creator/videos/10/comment-watch"
            api(base, "PUT", watch, {"enabled": True}, tokens["creator"])
            api(base, "POST", "/video/create/comment", {"videoId": 10, "content": "谢谢分享！"}, tokens["viewer"])
            api(base, "GET", watch, token=tokens["viewer"], code=40400)
            sql("UPDATE comment_watch_plan SET next_run_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE video_id=10")
            item = wait_for(lambda: next((item for item in api(base, "GET", watch, token=tokens["creator"])["items"]
                                         if item["state"] == "REVIEW"), None), "comment in review", process=first)
            comment_id = int(item["commentId"])
            approve = f"{watch}/{comment_id}/approve"
            # Freeze just the approval's send time so shutdown always happens
            # after the API commits and before the worker can pick it up.
            sql("""
                CREATE TRIGGER hold_restart_reply BEFORE UPDATE ON comment_watch_item FOR EACH ROW
                SET NEW.send_after = IF(OLD.state='REVIEW' AND NEW.state='APPROVED',
                                        UTC_TIMESTAMP(3)+INTERVAL 1 DAY, NEW.send_after)
            """)
            api(base, "POST", approve, {"text": REPLY}, tokens["creator"])
            state, reply_id, count = sql(f"""
                SELECT state,reply_id,(SELECT COUNT(*) FROM comment WHERE parent_comment_id={comment_id})
                FROM comment_watch_item WHERE comment_id={comment_id}
            """).split("\t")
            if state != "APPROVED" or not reply_id.isdecimal() or count != "0":
                raise AssertionError("Expected a durable and unsent approval before shutdown")
            stop(first)
            sql(f"""
                DROP TRIGGER hold_restart_reply;
                UPDATE comment_watch_item SET send_after=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND
                WHERE comment_id={comment_id};
            """)
            second = launch("after-restart")
            if first.pid == second.pid:
                raise AssertionError("Expected an independent business process")
            sent = wait_for(lambda: next((item for item in api(base, "GET", watch, token=tokens["creator"])["items"]
                                         if item["state"] == "SENT"), None), "recovered reply", process=second)
            api(base, "POST", approve, {"text": REPLY}, tokens["creator"])
            actual = sql(f"""
                SELECT COUNT(*),MIN(comment_id),(SELECT comment_count FROM video_stats WHERE video_id=10)
                FROM comment WHERE parent_comment_id={comment_id} AND user_id=1
            """).split("\t")
            if actual != ["1", reply_id, "2"] or str(sent["replyId"]) != reply_id:
                raise AssertionError("Recovered reply id, reply row count or video counter did not match")
            print(json.dumps({"status": "PASS", "processes": 2, "creatorStatus": sent["state"],
                              "authorReplies": int(actual[0]), "videoCommentCount": int(actual[2])}))
        except Exception:
            for log in starts:
                if log.is_file():
                    print(f"\n{log.name}\n" + "\n".join(
                        log.read_text(encoding="utf-8", errors="replace").splitlines()[-45:]))
            raise


if __name__ == "__main__":
    main()
