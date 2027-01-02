"""Non-blocking reminder checking PR visual before/after evidence for front/ changes.

Uses only the Python standard library and never mutates the repository or posts comments.
Always exits 0 so it never blocks PRs or dependency bots.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from typing import Iterable

BOT_ACTORS = frozenset({"dependabot[bot]", "renovate[bot]"})
MOTION_EXTENSIONS = (".gif", ".mp4", ".mov", ".webm")
IMAGE_EXTENSIONS = (".png", ".jpg", ".jpeg", ".webp")
HTML_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)
UNCHECKED_BOX_RE = re.compile(r"^\s*[-*]\s*\[\s\]")
MARKDOWN_IMAGE_RE = re.compile(
    r"!\[[^\]]*\]\(\s*([^)\s]+)(?:\s+[\"'][^\"']*[\"'])?\s*\)"
)
HTML_MEDIA_TAG_RE = re.compile(
    r"<(img|video|source)\b[^>]*?\bsrc\s*=\s*(?:[\"']([^\"']+)[\"']|([^\s\"'>]+))",
    re.IGNORECASE,
)
GITHUB_ATTACHMENT_RE = re.compile(
    r"https://github\.com/"
    r"(?:user-attachments/assets/[A-Za-z0-9-]+|[^/\s<>)\"']+/[^/\s<>)\"']+/assets/\d+/[A-Za-z0-9-]+)"
)
PLAIN_MEDIA_URL_RE = re.compile(
    r"https?://[^\s<>)\"']+\.(?:png|jpe?g|gif|webp|mp4|mov|webm)(?:\?[^\s<>)\"']*)?(?:#[^\s<>)\"']*)?",
    re.IGNORECASE,
)
EXEMPTION_PATTERNS = (
    re.compile(r"无界面改动"),
    re.compile(r"无界面变化"),
    re.compile(r"不涉及界面改动"),
    re.compile(r"不涉及界面变化"),
    re.compile(r"非界面改动"),
    re.compile(r"\bno\s+ui\s+changes?\b", re.IGNORECASE),
    re.compile(r"\bno\s+visual\s+changes?\b", re.IGNORECASE),
    re.compile(r"\bui\s*:\s*n/?a\b", re.IGNORECASE),
    re.compile(r"\bui\s+n/?a\b", re.IGNORECASE),
)
SAMPLE_FILE_LIMIT = 10


def normalize_path(path: str) -> str:
    """Normalize a repository-relative path for front/ prefix matching."""
    cleaned = path.strip().replace("\\", "/")
    while cleaned.startswith("./"):
        cleaned = cleaned[2:]
    return cleaned


def strip_html_comments(text: str) -> str:
    """Remove HTML comments so template instructions never trigger checks."""
    return HTML_COMMENT_RE.sub("", text or "")


def drop_unchecked_checkbox_lines(text: str) -> str:
    """Exclude unchecked Markdown checkbox lines such as empty template options."""
    return "\n".join(
        line for line in text.splitlines() if not UNCHECKED_BOX_RE.match(line)
    )


def url_extension_kind(url: str) -> str | None:
    """Classify a URL path extension as motion or image when recognizable."""
    base_url = url.split("?", 1)[0].split("#", 1)[0].lower()
    if base_url.endswith(MOTION_EXTENSIONS):
        return "motion"
    if base_url.endswith(IMAGE_EXTENSIONS):
        return "image"
    return None


def extract_media_items(body: str) -> dict:
    """Extract deduplicated screenshot/recording references from PR body text."""
    cleaned = strip_html_comments(body)
    items: dict[str, str] = {}

    for match in MARKDOWN_IMAGE_RE.finditer(cleaned):
        url = match.group(1).strip().strip("<>")
        if not url:
            continue
        kind = "motion" if url_extension_kind(url) == "motion" else "image"
        items[url] = kind

    for match in HTML_MEDIA_TAG_RE.finditer(cleaned):
        tag_name = match.group(1).lower()
        url = (match.group(2) or match.group(3) or "").strip()
        if not url:
            continue
        if tag_name in {"video", "source"} or url_extension_kind(url) == "motion":
            items[url] = "motion"
        else:
            items.setdefault(url, "image")

    for match in GITHUB_ATTACHMENT_RE.finditer(cleaned):
        url = match.group(0).strip()
        if url not in items:
            items[url] = "attachment"

    for match in PLAIN_MEDIA_URL_RE.finditer(cleaned):
        url = match.group(0).strip()
        if url not in items:
            items[url] = url_extension_kind(url) or "image"

    kinds = list(items.values())
    has_motion = any(kind in {"motion", "attachment"} for kind in kinds)
    return {
        "urls": list(items.keys()),
        "count": len(items),
        "has_motion": has_motion,
    }


def has_exemption(body: str) -> tuple[bool, str | None]:
    """Detect explicit non-UI exemption statements after stripping comments and empty boxes."""
    cleaned = drop_unchecked_checkbox_lines(strip_html_comments(body))
    for pattern in EXEMPTION_PATTERNS:
        match = pattern.search(cleaned)
        if match:
            return True, match.group(0)
    return False, None


def has_before_after_context(body: str) -> bool:
    """Check whether PR text explicitly indicates before/after comparison context."""
    lowered = strip_html_comments(body).lower()
    return (
        ("改前" in lowered and "改后" in lowered)
        or ("before" in lowered and "after" in lowered)
        or "对比" in lowered
        or "对照" in lowered
    )


def evaluate_pr(
    changed_files: Iterable[str],
    body: str,
    actor: str = "",
    extra_actors: Iterable[str] = (),
) -> dict:
    """Evaluate whether a PR touching front/ includes visual evidence or an exemption."""
    front_files = sorted(
        {
            normalized
            for raw_path in changed_files
            if (normalized := normalize_path(raw_path)).startswith("front/")
        }
    )
    if not front_files:
        return {
            "status": "SKIP",
            "reason": "未触及 front/ 目录。",
            "front_files": [],
            "media_count": 0,
            "has_motion": False,
            "single_image_hint": False,
            "exemption": None,
        }

    actors = [item.strip().lower() for item in (actor, *extra_actors) if item and item.strip()]
    matched_bot = next((name for name in actors if name in BOT_ACTORS), None)
    if matched_bot:
        return {
            "status": "SKIP",
            "reason": f"跳过依赖机器人 PR（{matched_bot}）。",
            "front_files": front_files,
            "media_count": 0,
            "has_motion": False,
            "single_image_hint": False,
            "exemption": None,
        }

    media = extract_media_items(body)
    if media["count"] > 0:
        single_image_hint = (
            media["count"] == 1
            and not media["has_motion"]
            and not has_before_after_context(body)
        )
        return {
            "status": "PASS",
            "reason": f"检测到 {media['count']} 处可视化媒体。",
            "front_files": front_files,
            "media_count": media["count"],
            "has_motion": media["has_motion"],
            "single_image_hint": single_image_hint,
            "exemption": None,
        }

    exempt, phrase = has_exemption(body)
    if exempt:
        return {
            "status": "EXEMPT",
            "reason": f"已声明豁免（{phrase}）。",
            "front_files": front_files,
            "media_count": 0,
            "has_motion": False,
            "single_image_hint": False,
            "exemption": phrase,
        }

    return {
        "status": "REMIND",
        "reason": "改动触及 front/，但 PR 描述未检测到改前/改后截图、录屏动图或“无界面改动”说明。",
        "front_files": front_files,
        "media_count": 0,
        "has_motion": False,
        "single_image_hint": False,
        "exemption": None,
    }


def format_summary(result: dict) -> str:
    """Render a concise Markdown summary for $GITHUB_STEP_SUMMARY."""
    status = result["status"]
    front_files = result["front_files"]
    lines = ["## 界面前后对照检查（非阻塞提醒）", ""]
    lines.append(f"- 状态：`{status}`")
    lines.append(f"- 说明：{result['reason']}")
    if front_files:
        lines.append(f"- 触及前端文件数：{len(front_files)}")
        lines.append("")
        lines.append("前端改动样例：")
        for path in front_files[:SAMPLE_FILE_LIMIT]:
            lines.append(f"- `{path}`")
        if len(front_files) > SAMPLE_FILE_LIMIT:
            lines.append(f"- …… 另有 {len(front_files) - SAMPLE_FILE_LIMIT} 个文件")
    if result.get("single_image_hint"):
        lines.append("")
        lines.append(
            "> 提示：仅检测到 1 张静态图片，请审阅者确认画面已涵盖改前与改后对照；"
            "若涉及交互流程、弹窗或动效，请补充简短录屏或动图。"
        )
    if status == "REMIND":
        lines.append("")
        lines.append("### 如何补充")
        lines.append(
            "- 涉及用户可见的界面或交互改动：直接把同场景、同演示数据、同视口（建议覆盖桌面与移动端）"
            "的改前/改后对照截图或录屏动图拖入 PR 描述框，不要提交进代码仓库；上传前确认无密钥、隐私或本机路径。"
        )
        lines.append(
            "- 不涉及界面表现（例如纯文档、纯内部整理）：在 PR 描述中勾选或写明“无界面改动”及原因。"
        )
    lines.append("")
    return "\n".join(lines)


def escape_annotation(text: str) -> str:
    """Escape characters reserved by GitHub Actions workflow commands."""
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def load_event_data(event_path: str | None) -> tuple[str, list[str]]:
    """Read PR body and relevant actor logins from the GitHub event JSON."""
    if not event_path:
        return "", []
    path = Path(event_path)
    if not path.is_file():
        return "", []
    payload = json.loads(path.read_text(encoding="utf-8"))
    pull_request = payload.get("pull_request") or {}
    body = pull_request.get("body") or ""
    actors = []
    for section in (pull_request.get("user"), payload.get("sender")):
        if isinstance(section, dict) and section.get("login"):
            actors.append(str(section["login"]))
    return body, actors


def read_git_changed_files(base: str, head: str) -> list[str] | None:
    """Return changed file paths between base and head, or None if diff cannot run."""
    try:
        completed = subprocess.run(
            ["git", "diff", "--name-only", base, head],
            check=True,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except (OSError, subprocess.CalledProcessError) as exc:
        print(f"Skipping UI evidence check: unable to diff {base}..{head}: {exc}", file=sys.stderr)
        return None
    return [line for line in completed.stdout.splitlines() if line.strip()]


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--event-path", default=os.environ.get("GITHUB_EVENT_PATH"))
    parser.add_argument("--base", default="HEAD^1")
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--changed-files", nargs="*")
    parser.add_argument("--body-file", type=Path)
    parser.add_argument("--actor", default="")
    parser.add_argument("--summary-path", default=os.environ.get("GITHUB_STEP_SUMMARY"))
    parser.add_argument(
        "--github-warning",
        action="store_true",
        default=os.environ.get("GITHUB_ACTIONS", "").lower() == "true",
    )
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        event_body, event_actors = load_event_data(args.event_path)
    except (OSError, ValueError) as exc:
        print(f"Skipping UI evidence check: unable to read event payload: {exc}", file=sys.stderr)
        return 0

    if args.body_file is not None:
        try:
            body = args.body_file.read_text(encoding="utf-8")
        except OSError as exc:
            print(f"Skipping UI evidence check: unable to read body file: {exc}", file=sys.stderr)
            return 0
    else:
        body = event_body

    if args.changed_files is not None:
        changed_files = args.changed_files
    else:
        diff_files = read_git_changed_files(args.base, args.head)
        if diff_files is None:
            return 0
        changed_files = diff_files

    result = evaluate_pr(changed_files, body, actor=args.actor, extra_actors=event_actors)
    summary = format_summary(result)

    if args.summary_path:
        summary_file = Path(args.summary_path)
        summary_file.parent.mkdir(parents=True, exist_ok=True)
        with summary_file.open("a", encoding="utf-8", newline="\n") as handle:
            handle.write(summary)

    if result["status"] == "REMIND" and args.github_warning:
        message = (
            f"本次改动触及 {len(result['front_files'])} 个 front/ 文件，"
            "但 PR 描述中未检测到改前/改后截图、录屏动图或“无界面改动”说明。"
            "请在 PR 描述框直接贴图/录屏（不要提交进仓库），或勾选/注明“无界面改动”及原因。"
        )
        print(f"::warning title=前端改动缺少界面前后对照::{escape_annotation(message)}")

    print(json.dumps(result, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
