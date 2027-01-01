"""Prepare disposable MySQL fixtures and require an executed watch HTTP test."""
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET

SITE = Path("deploy/site")
REPORT = Path("target/surefire-reports/TEST-com.orangecode.tianmu.application.CommentWatchHttpIntegrationTest.xml")


def prepare(mode):
    if mode not in ("fresh", "upgrade"):
        raise ValueError(mode)
    REPORT.unlink(missing_ok=True)
    db = "comment_watch_http_it_" + mode
    sql = f"CREATE DATABASE {db} CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;\nUSE {db};\n"
    if mode == "upgrade":
        # Keep the non-watch tables, omitting the index added by the P1 migration.
        base, marker, _ = (SITE / "business-schema.sql").read_text(encoding="utf8").partition(
            "CREATE TABLE IF NOT EXISTS comment_watch_plan")
        index = "INDEX idx_comment_video_parent_user"
        if not marker or base.count(index) != 1:
            raise ValueError("Update the legacy fixture for the new schema layout")
        sql += "\n".join(line for line in base.splitlines() if index not in line) + "\n"
        for migration in ("20261203_comment_watch.sql", "20261218_comment_watch_p1.sql",
                          "20270101_comment_watch_delivery.sql"):
            sql += (SITE / "migrations" / migration).read_text(encoding="utf8") + "\n"
    subprocess.run(
        ["docker", "exec", "-i", "-e", "MYSQL_PWD", os.environ["MYSQL_CONTAINER"],
         "mysql", "-uroot", "--default-character-set=utf8mb4"],
        env={**os.environ, "MYSQL_PWD": os.environ["COMMENT_WATCH_HTTP_PASSWORD"]},
        input=sql.encode(), check=True)


def verify(path=REPORT):
    suite = ET.parse(path).getroot()
    count = int(suite.attrib["tests"])
    if (not count or count != len(suite.findall("testcase"))
            or any(int(suite.attrib[key]) for key in ("skipped", "errors", "failures"))):
        raise SystemExit("Expected executed, successful comment watch HTTP tests")
    print(f"Verified {count} comment watch HTTP test(s)")


if __name__ == "__main__":
    if sys.argv[1:] == ["verify"]:
        verify()
    elif len(sys.argv) == 3 and sys.argv[1] == "prepare":
        prepare(sys.argv[2])
    else:
        raise SystemExit("Usage: comment_watch_ci.py prepare fresh|upgrade OR verify")
