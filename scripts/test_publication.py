"""Security regressions for the publication scanner; synthetic inputs only."""
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("publication", Path(__file__).with_name("check_publication.py"))
scanner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(scanner)


class PublicationScannerTest(unittest.TestCase):
    def test_staged_reads_index_and_refuses_private_paths(self):
        paths = b".env.local\0outputs/raw.csv\0.env.example\0my notes.txt\0"
        with patch.object(scanner, "git", side_effect=[paths, b"", b"password: synthetic-value"]) as git:
            count, items = scanner.check_staged()
        self.assertEqual(4, count)
        self.assertEqual(["private-path", "private-path", "credential-literal"],
                         [item["rule"] for item in items])
        git.assert_called_with("show", ":my notes.txt")

    def test_comment_watch_smoke_has_no_literal_minio_credentials(self):
        script = Path(__file__).with_name("smoke_comment_watch_restart.py")
        self.assertEqual([], scanner.findings(script.name, script.read_bytes()))
        for key in ("ACCESS_KEY", "SECRET_KEY"):
            literal = f'    TIANMU_MINIO_{key}="synthetic-fixture",'
            self.assertEqual("credential-literal", scanner.findings(script.name, literal.encode())[0]["rule"])

    def test_credentials_in_java_yaml_and_docs_are_reported_without_values(self):
        synthetic = "synthetic-credential-for-test"
        for path, content in [("Config.java", 'public static final String EMAIL_PASSWORD = "' + synthetic + '";'),
                              ("application.yml", "    password: " + synthetic),
                              ("guide.md", 'secret-key: "' + synthetic + '"')]:
            with self.subTest(path=path):
                result = scanner.findings(path, content.encode())
                self.assertEqual("credential-literal", result[0]["rule"])
                self.assertNotIn(synthetic, str(result))

    def test_expressions_environment_refs_and_redaction_are_not_credentials(self):
        for path, content in [("Config.java", "String password = request.getPassword();"),
                              ("Config.java", 'private String password = "";'),
                              ("Config.java", 'public String toString() { return "apiKey=[REDACTED]"; }'),
                              ("application.yml", "password: ${DB_PASSWORD}"),
                              ("mvnw", 'case "$MVNW_PASSWORD" in')]:
            with self.subTest(path=path):
                self.assertEqual([], scanner.findings(path, content.encode()))

    def test_tokens_are_detected_in_comments_without_exposing_values(self):
        token = "sk-" + "x" * 30
        result = scanner.findings("notes.md", ("# " + token).encode())
        self.assertEqual("model-key", result[0]["rule"])
        self.assertNotIn(token, str(result))

    def test_binary_is_not_decoded_and_history_finding_keeps_blob_identity(self):
        self.assertEqual([], scanner.findings("asset.bin", b"\x00\xff"))
        result = scanner.findings("deleted.yml", b"password: synthetic-private-value", "blob-id")
        self.assertEqual("blob-id", result[0]["blob"])

    def test_six_previously_missed_credential_forms_are_detected(self):
        samples = [
            ("config.json", '{"pass' + 'word": "synthetic-json-value"}'),
            ("client.py", "cfg = {'api_" + "key': 'synthetic-py-value'}"),
            ("deploy.yml", "  - PASS" + "WORD=synthetic-yaml-value"),
            ("app.env", "API_" + "KEY=ABCDEF123456_SECRET_XYZ"),
            ("users.sql", 'pass' + 'word = "$2a$10$syntheticHashValue"'),
            ("app.js", "const opts = { host: 'localhost', api" + "Key: 'synthetic-js-value' };"),
        ]
        for path, content in samples:
            with self.subTest(path=path):
                result = scanner.findings(path, content.encode())
                self.assertEqual("credential-literal", result[0]["rule"], f"{path}: {content}")

    def test_worktree_reports_skipped_large_files(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            big = Path(tmp) / "oversized.txt"
            big.write_bytes(b"x" * (scanner.MAX_BYTES + 1))
            with patch.object(scanner, "ROOT", Path(tmp)), patch.object(
                scanner, "git", side_effect=[b"oversized.txt\x00", b""]
            ):
                count, items, skipped = scanner.check_worktree()
            self.assertEqual(1, count)
            self.assertEqual([], items)
            self.assertEqual(["oversized.txt"], skipped)

    def test_parameter_expansion_defaults_and_command_echo_are_detected(self):
        flagged = [
            ("deploy.yml", "password: ${DB_PASSWORD:-myRealSecret12345}"),
            ("app.yml", "password: ${DB_PASS:realSpringDefaultSecret}"),
            ("app.yml", "password: ${EMPTY:+hardcodedSecretValue}"),
            ("app.yml", "secret_key: ${JWT_SECRET:abc123def456}"),
            ("app.env", "API_KEY=$(echo realSecret12345)"),
            ("app.env", "API_KEY=${DB_PASSWORD:-}trailingSecret"),
        ]
        for path, content in flagged:
            with self.subTest(flagged=content):
                result = scanner.findings(path, content.encode())
                self.assertEqual("credential-literal", result[0]["rule"], f"{path}: {content}")
        allowed = [
            ("application.yml", "password: ${DB_PASSWORD}"),
            ("application.yml", "password: ${DB_PASSWORD:}"),
            ("application.yml", "password: ${DB_PASSWORD:-}"),
            ("application.yml", "api-key: ${VIDEO_MODEL_API_KEY:${DEEPSEEK_API_KEY:}}"),
            ("compose.yml", "MYSQL_PASSWORD: ${AGENT_DB_PASSWORD:?Set AGENT_DB_PASSWORD}"),
            ("mvnw", 'case "${MVNW_PASSWORD:+has-password}" in'),
            ("deploy.sh", 'export CLICKHOUSE_PASSWORD="$(cat /run/secrets/clickhouse-password)"'),
            ("ci.yml", 'JWT_SECRET_BASE64="$(openssl rand -base64 32)"'),
        ]
        for path, content in allowed:
            with self.subTest(allowed=content):
                self.assertEqual([], scanner.findings(path, content.encode()), f"{path}: {content}")


if __name__ == "__main__":
    unittest.main()
