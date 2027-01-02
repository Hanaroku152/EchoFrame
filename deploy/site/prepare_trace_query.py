"""Provision the site's SELECT-only Trace reader. Never print credentials or database errors."""
import argparse
import hashlib
import os
from pathlib import Path
import secrets
import subprocess

parser = argparse.ArgumentParser()
parser.add_argument('--config', type=Path, required=True)
parser.add_argument('--clickhouse-container', default='tianmu-staging-clickhouse-1')
parser.add_argument('--rotate', action='store_true')
args = parser.parse_args()
directory = args.config.resolve() / 'secrets'
directory.mkdir(parents=True, mode=0o700, exist_ok=True)
os.chmod(str(directory), 0o700)
password_file = directory / 'trace-query-password'


def write_secret_file(target):
    descriptor = os.open(str(target), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o400)
    with os.fdopen(descriptor, 'w', encoding='utf-8') as output:
        output.write(secrets.token_hex(32))
        if hasattr(os, 'fchmod'):
            os.fchmod(output.fileno(), 0o400)
    if hasattr(os, 'chown'):
        os.chown(str(target), 10001, 10001)


tmp_file = None
try:
    if args.rotate:
        tmp_file = directory / ('.trace-query-password.' + secrets.token_hex(8) + '.tmp')
        write_secret_file(tmp_file)
        active_file = tmp_file
    else:
        if not password_file.exists():
            write_secret_file(password_file)
        active_file = password_file
    password = active_file.read_text(encoding='utf-8').strip()
    if len(password) < 32:
        raise SystemExit('Trace reader secret does not meet length requirements')
    digest = hashlib.sha256(password.encode()).hexdigest()
    user_sql = ("CREATE USER IF NOT EXISTS trace_reader IDENTIFIED WITH sha256_hash BY '" + digest + "';\n"
                + ("ALTER USER trace_reader IDENTIFIED WITH sha256_hash BY '" + digest + "';\n" if args.rotate else ""))
    sql = (user_sql +
           "GRANT SELECT ON tianmu_trace.trace_spans TO trace_reader;\n"
           "GRANT SELECT ON tianmu_trace.trace_spans_current TO trace_reader;\n"
           "ALTER USER trace_reader SETTINGS readonly=2;\n")
    result = subprocess.run(['docker', 'exec', '-i', args.clickhouse_container, 'sh', '-c',
        'export CLICKHOUSE_PASSWORD="$(cat /run/secrets/clickhouse-password)"; exec clickhouse-client --user trace_admin --multiquery'],
        input=sql.encode(), stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
    if result.returncode:
        raise SystemExit('Trace reader provisioning failed; inspect private server diagnostics')
    if tmp_file is not None:
        os.replace(str(tmp_file), str(password_file))
        tmp_file = None
finally:
    if tmp_file is not None:
        try:
            if os.name == 'nt':
                os.chmod(str(tmp_file), 0o600)
            tmp_file.unlink()
        except OSError:
            pass
print('Trace reader SELECT grants prepared; verify authentication through the application before activation.')
