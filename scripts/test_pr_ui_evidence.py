"""Offline tests for the non-blocking PR UI visual evidence reminder."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import re
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "pr_ui_evidence", Path(__file__).with_name("check_pr_ui_evidence.py")
)
CHECKER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CHECKER)


class PrUiEvidenceTest(unittest.TestCase):
    def test_skips_when_no_front_files_changed(self):
        result = CHECKER.evaluate_pr(["docs/README.md", "src/App.java"], "")
        self.assertEqual("SKIP", result["status"])
        self.assertEqual([], result["front_files"])

    def test_skips_dependency_bot_pull_requests(self):
        for bot in ("dependabot[bot]", "renovate[bot]"):
            with self.subTest(bot=bot):
                result = CHECKER.evaluate_pr(
                    ["front/package.json"], "", actor=bot
                )
                self.assertEqual("SKIP", result["status"])

    def test_blank_repository_template_triggers_reminder(self):
        template = (ROOT / ".github/pull_request_template.md").read_text(encoding="utf-8")
        result = CHECKER.evaluate_pr(["front/src/App.vue"], template)
        self.assertEqual("REMIND", result["status"])
        self.assertEqual(0, result["media_count"])
        self.assertIsNone(result["exemption"])

    def test_media_and_exemption_inside_html_comments_are_ignored(self):
        body = (
            "<!-- ![fake](https://example.com/before.png) -->\n"
            "<!-- 无界面改动 -->\n"
            "- [ ] 无界面改动\n"
        )
        result = CHECKER.evaluate_pr(["front/src/views/Home.vue"], body)
        self.assertEqual("REMIND", result["status"])

    def test_recognizes_markdown_html_and_github_attachment_media(self):
        cases = [
            (
                "markdown-pair",
                "改前：![before](https://example.com/a.png)\n改后：![after](https://example.com/b.png)",
                2,
                False,
            ),
            (
                "html-img",
                '<img alt="before" src="https://example.com/a.webp"><img src="https://example.com/b.webp">',
                2,
                False,
            ),
            (
                "html-video",
                '<video controls src="https://example.com/demo.mp4"></video>',
                1,
                True,
            ),
            (
                "github-attachment-bare",
                "https://github.com/user-attachments/assets/12345678-aaaa-bbbb-cccc-1234567890ab",
                1,
                True,
            ),
            (
                "github-markdown-image",
                "![shot](https://github.com/user-attachments/assets/12345678-aaaa-bbbb-cccc-1234567890ab)",
                1,
                False,
            ),
        ]
        for label, body, count, has_motion in cases:
            with self.subTest(label=label):
                result = CHECKER.evaluate_pr(["front/src/App.vue"], body)
                self.assertEqual("PASS", result["status"])
                self.assertEqual(count, result["media_count"])
                self.assertEqual(has_motion, result["has_motion"])

    def test_single_static_image_adds_gentle_summary_hint(self):
        result = CHECKER.evaluate_pr(
            ["front/src/App.vue"],
            "![screenshot](https://example.com/after.png)",
        )
        self.assertEqual("PASS", result["status"])
        self.assertTrue(result["single_image_hint"])
        summary = CHECKER.format_summary(result)
        self.assertIn("仅检测到 1 张静态图片", summary)

    def test_recognizes_checked_or_inline_exemption(self):
        for body in (
            "- [x] 无界面改动（仅调整工具函数）",
            "本次 PR 说明：no UI change, refactor helper only.",
            "UI: N/A",
        ):
            with self.subTest(body=body):
                result = CHECKER.evaluate_pr(["front/src/utils/date.js"], body)
                self.assertEqual("EXEMPT", result["status"])

    def test_cli_emits_warning_and_summary_with_zero_exit_code(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            event_file = temp / "event.json"
            summary_file = temp / "summary.md"
            event_file.write_text(
                json.dumps(
                    {
                        "pull_request": {
                            "body": "- [ ] 无界面改动\n",
                            "user": {"login": "contributor"},
                        },
                        "sender": {"login": "contributor"},
                    }
                ),
                encoding="utf-8",
            )
            stdout = io.StringIO()
            with contextlib.redirect_stdout(stdout):
                code = CHECKER.main(
                    [
                        "--event-path",
                        str(event_file),
                        "--changed-files",
                        "front/src/App.vue",
                        "--summary-path",
                        str(summary_file),
                        "--github-warning",
                    ]
                )
            self.assertEqual(0, code)
            output = stdout.getvalue()
            self.assertIn("::warning title=前端改动缺少界面前后对照::", output)
            self.assertTrue(summary_file.is_file())
            summary = summary_file.read_text(encoding="utf-8")
            self.assertIn("`REMIND`", summary)
            self.assertIn("front/src/App.vue", summary)

    def test_workflow_and_docs_contract(self):
        workflow = (ROOT / ".github/workflows/pr-ui-evidence.yml").read_text(
            encoding="utf-8"
        )
        for event_type in ("opened", "edited", "synchronize", "reopened"):
            self.assertIn(event_type, workflow)
        self.assertIn("contents: read", workflow)
        self.assertNotIn("github.event.pull_request.body", workflow)
        self.assertRegex(
            workflow, re.compile(r"uses:\s+actions/checkout@[0-9a-f]{40}")
        )
        self.assertRegex(
            workflow, re.compile(r"uses:\s+actions/setup-python@[0-9a-f]{40}")
        )

        contributing = (ROOT / "CONTRIBUTING.md").read_text(encoding="utf-8")
        self.assertIn(".github/workflows/pr-ui-evidence.yml", contributing)
        self.assertIn("无界面改动", contributing)
        self.assertTrue((ROOT / ".github/workflows/pr-ui-evidence.yml").is_file())

        template = (ROOT / ".github/pull_request_template.md").read_text(
            encoding="utf-8"
        )
        self.assertIn("## 界面前后对照", template)
        self.assertIn("| 改前 | 改后 |", template)


if __name__ == "__main__":
    unittest.main()
