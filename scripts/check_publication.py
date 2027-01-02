"""Offline, dependency-free publication checks. Never prints matched secret values.

By default inspect tracked and non-ignored untracked files in the working tree.
--history inspects every reachable Git blob, including deleted files, without
rewriting history. A failure requires review/rotation, not automatic deletion.
This heuristic check complements a dedicated secret scanner; it is not a proof
that credentials or third-party copyrighted material are absent.
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
TOKEN = re.compile(r"\bsk-[A-Za-z0-9_-]{20,}\b")
JWT = re.compile(r"\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{20,}\b")
PRIVATE = re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----")
ASSIGNMENT = re.compile(
    r"(?i)(?:^|[\s,{(;#-])[\"']?(?:(?:public|private|protected|static|final|volatile|export)\s+)*(?:(?:String|var)\s+)?"
    r"(?:[\w.-]*(?:password|passwd|secret[_-]?key|token[_-]?secret[_-]?key|"
    r"api[_-]?key|access[_-]?key|smtp[_-]?password|jwt[_-]?secret[_-]?base64))"
    r"[\"']?\s*[:=](?!=)\s*([\"']?)([^\"'\r\n;,}\s]+)"
)
ALLOWED = {"ci-only-test-password", "simulation-only", "test-only", "unused", "invalid",
           "password", "true", "false", "null", "none", "str", "string", "required",
           "redacted", "[redacted]"}
MAX_BYTES = 2 * 1024 * 1024


def git(*args):
    return subprocess.run(["git", *args], cwd=ROOT, check=True, capture_output=True).stdout


SAFE_CMD_SUBST = re.compile(
    r'\$\((?:cat\s+(?:/run/secrets/[A-Za-z0-9._-]+|"\$[A-Za-z_][A-Za-z0-9_]*"|\$[A-Za-z_][A-Za-z0-9_]*)'
    r'|openssl\s+rand\s+-(?:base64|hex)\s+[0-9]+)\)'
)
SHELL_CASE_TEST = re.compile(r'^\s*case\s+"\$\{[A-Za-z_][A-Za-z0-9_]*:\+[A-Za-z0-9_-]+\}"\s+in\b')


def _extract_balanced(text, start, open_ch, close_ch):
    depth = 0
    for idx in range(start, len(text)):
        ch = text[idx]
        if ch == open_ch:
            depth += 1
        elif ch == close_ch:
            depth -= 1
            if depth == 0:
                return text[start:idx + 1]
    return None


def _is_safe_param_expansion(text):
    if not text.startswith("${") or not text.endswith("}"):
        return False
    inner = text[2:-1]
    match = re.fullmatch(r"([A-Za-z_][A-Za-z0-9_.-]*)(?:(:\?)(.*)|(:-|-|:)(.*))?", inner)
    if not match:
        return False
    if match.group(2) == ":?":
        return True
    if match.group(4) is None:
        return True
    fallback = match.group(5)
    return fallback == "" or _is_safe_param_expansion(fallback)


def _is_exempt_substitution(tail, quote):
    if tail.startswith("${"):
        expr = _extract_balanced(tail, 0, "{", "}")
        if not expr or not _is_safe_param_expansion(expr):
            return False
        after = tail[len(expr):]
        if quote:
            return after.startswith(quote)
        return after == "" or bool(re.match(r"[\s,;)]", after))
    if tail.startswith("$("):
        match = SAFE_CMD_SUBST.match(tail)
        if not match:
            return False
        after = tail[match.end():]
        if quote:
            return after.startswith(quote)
        return after == "" or bool(re.match(r"[\s,;)]", after))
    return False


def _is_exempt_value(quote, raw_value, tail=""):
    value = raw_value.lower()
    if len(value) < 4 or value in ALLOWED:
        return True
    if not raw_value.startswith("[") and raw_value.rstrip("]").lower() == "redacted":
        return True
    if tail.startswith(("${", "$(")):
        return _is_exempt_substitution(tail, quote)
    if not quote and raw_value.startswith("$"):
        return True
    if value.startswith(("<", "os.", "system.", "env.", "getenv", "process.",
                        "config.", "settings.", "arguments.", "request.", "this.", "self.", "re.", "(?:")):
        return True
    if re.fullmatch(r"[A-Z_][A-Z_.]*", raw_value):
        return True
    if quote == "" and re.fullmatch(r"[A-Z][A-Z0-9_]*\.[A-Z0-9_.]+", raw_value):
        return True
    return False


def findings(path, raw, oid=None):
    if len(raw) > MAX_BYTES or b"\x00" in raw:
        return []
    try:
        content = raw.decode("utf-8-sig")
    except UnicodeError:
        return []
    result = []
    for number, line in enumerate(content.splitlines(), 1):
        rules = set()
        for name, pattern in [("model-key", TOKEN), ("signed-jwt", JWT), ("private-key", PRIVATE)]:
            if pattern.search(line):
                rules.add(name)
        stripped = line.lstrip()
        if not (stripped.startswith(("#", "//")) or (stripped.startswith("*") and not stripped.startswith("*)"))):
            case_match = SHELL_CASE_TEST.match(line)
            for match in ASSIGNMENT.finditer(line):
                if path.endswith((".java", ".py")) and not match[1]:
                    continue  # Variable/method expressions are not credential literals.
                if case_match and match.start() < case_match.end():
                    continue
                if not _is_exempt_value(match[1], match[2], line[match.start(2):]):
                    rules.add("credential-literal")
        for rule in sorted(rules):
            item = {"path": path, "line": number, "rule": rule}
            if oid:
                item["blob"] = oid
            result.append(item)
    return result


def check_staged():
    paths = git("diff", "--cached", "--no-renames", "--diff-filter=AMT",
                "--name-only", "-z").decode().split("\0")[:-1]
    result = []
    for path in paths:
        name = Path(path).name.lower()
        if ((name == ".env" or name.startswith(".env.")) and name != ".env.example"
                or name.endswith((".pem", ".key", ".p12", ".keystore", ".jks", "-env.json"))
                or name in {"application-local.yml", "application-local.yaml", "application-secrets.yml"}
                or path.startswith(("outputs/", "var/", "work/"))):
            result.append({"path": path, "rule": "private-path"})
            continue
        result.extend(findings(path, git("show", ":" + path)))
    return len(paths), result


def check_worktree():
    paths = set(git("ls-files", "-z").decode().split("\0"))
    paths.update(git("ls-files", "--others", "--exclude-standard", "-z").decode().split("\0"))
    result, skipped, count = [], [], 0
    for path in sorted(paths - {""}):
        file = ROOT / path
        if file.is_file() and not file.is_symlink():
            raw = file.read_bytes()
            count += 1
            if len(raw) > MAX_BYTES:
                skipped.append(path)
                continue
            result.extend(findings(path, raw))
    return count, result, skipped


def check_history():
    objects = git("rev-list", "--objects", "--all").decode().splitlines()
    locations = dict(line.split(" ", 1) for line in objects if " " in line)
    request = "".join(oid + "\n" for oid in locations).encode()
    headers = subprocess.run(["git", "cat-file", "--batch-check"], cwd=ROOT,
                             input=request, capture_output=True, check=True).stdout.decode().splitlines()
    blobs, skipped = [], []
    for line in headers:
        parts = line.split()
        if len(parts) == 3 and parts[1] == "blob":
            if int(parts[2]) <= MAX_BYTES:
                blobs.append(parts[0])
            else:
                skipped.append(locations[parts[0]])
    raw = subprocess.run(["git", "cat-file", "--batch"], cwd=ROOT,
                         input="".join(oid + "\n" for oid in blobs).encode(),
                         capture_output=True, check=True).stdout
    offset, result = 0, []
    for oid in blobs:
        end = raw.index(b"\n", offset)
        size = int(raw[offset:end].split()[-1])
        content = raw[end + 1:end + 1 + size]
        offset = end + 1 + size + 1
        result.extend(findings(locations[oid], content, oid))
    return len(blobs), result, sorted(set(skipped))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    scope = parser.add_mutually_exclusive_group()
    scope.add_argument("--history", action="store_true")
    scope.add_argument("--staged", action="store_true", help="Inspect changed files in the Git index")
    parser.add_argument("--report", type=Path, help="Write only paths, line numbers, rules and blob IDs")
    args = parser.parse_args()
    label, check = "working-tree", check_worktree
    if args.history:
        label, check = "reachable-git-history", check_history
    elif args.staged:
        label, check = "staged", check_staged
    outcome = check()
    if len(outcome) == 3:
        count, items, skipped = outcome
    else:
        count, items = outcome
        skipped = []
    report = {"scope": label,
              "status": "REVIEW_REQUIRED" if items else "PASS", "filesOrBlobs": count,
              "skippedLargeFiles": skipped, "findings": items, "matchedValuesIncluded": False}
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(json.dumps({key: value for key, value in report.items() if key != "findings"}))
    for item in items:
        print(json.dumps(item, ensure_ascii=True))
    return 1 if items else 0


if __name__ == "__main__":
    sys.exit(main())
