"""Export one acceptance run's persisted report, Kafka/ClickHouse spans and sanitized I/O.

Run on the deployment host. Uses the dedicated acceptance account's current Redis
session, without logging in again or printing credentials. Output is private.
"""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import urllib.request
import uuid

TRACE_ID_PATTERN = re.compile(r'[0-9a-f]{32}')
SHA256_PATTERN = re.compile(r'[0-9a-f]{64}')
SAFE_ID_PATTERN = re.compile(r'[A-Za-z0-9][A-Za-z0-9._-]{0,127}')


def validate_ref(ref):
    parts = str(ref).split('/')
    if len(parts) != 4:
        raise SystemExit(f'Invalid trace payload reference: {ref!r}')
    span_id, direction, size, digest = parts
    if (not re.fullmatch(r'[0-9a-fA-F]{1,64}', span_id)
            or not re.fullmatch(r'[a-z][a-z0-9_]{0,31}', direction)
            or not size.isdigit()
            or not SHA256_PATTERN.fullmatch(digest)):
        raise SystemExit(f'Invalid trace payload reference segment: {ref!r}')
    return span_id, direction, int(size), digest


def validate_trace_id(trace_id):
    if not isinstance(trace_id, str) or not TRACE_ID_PATTERN.fullmatch(trace_id):
        raise SystemExit(f'Invalid traceId in run snapshot: {trace_id!r}')
    return trace_id


def validate_artifact_id(artifact_id):
    if not isinstance(artifact_id, str) or not SAFE_ID_PATTERN.fullmatch(artifact_id) or '..' in artifact_id:
        raise SystemExit(f'Invalid artifactId: {artifact_id!r}')
    return artifact_id


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--run-id', required=True, type=uuid.UUID)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--allow-failed', action='store_true')
    args = parser.parse_args()
    run_id = str(args.run_id)
    out = args.output
    out.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(str(out), 0o700)

    def mysql(sql):
        command = ['docker', 'exec', '-i', 'tianmu-site-business-mysql-1', 'sh', '-c',
            'export MYSQL_PWD="$(cat /run/secrets/site-mysql-root-password)"; exec mysql -uroot --batch --raw --skip-column-names tianmu_site_agent']
        return subprocess.check_output(command, input=sql.encode(), timeout=30).decode().splitlines()

    rows = mysql("SELECT snapshot_json FROM agent_run WHERE run_id='" + run_id + "';")
    if not rows:
        raise SystemExit(f'Run not found: {run_id}')
    snapshot = json.loads(rows[0])
    trace_id = validate_trace_id(snapshot.get('traceId'))
    if snapshot['status'] != 'SUCCEEDED' and not args.allow_failed:
        print(json.dumps({k: snapshot.get(k) for k in ('runId', 'status', 'errorCode', 'steps', 'traceId')}))
        raise SystemExit(1)

    command = ['docker', 'exec', '-i', 'tianmu-staging-clickhouse-1', 'sh', '-c',
        'export CLICKHOUSE_PASSWORD="$(cat /run/secrets/clickhouse-password)"; exec clickhouse-client --user trace_admin --format JSONEachRow']
    query = "SELECT envelope_json FROM tianmu_trace.trace_spans_current WHERE trace_id='" + trace_id + "' ORDER BY start_time;"
    spans = [json.loads(json.loads(line)['envelope_json']) for line in subprocess.check_output(command, input=query.encode(), timeout=30).decode().splitlines()]
    root = next((span for span in spans if span.get('name') == 'agent.run'), None)
    if root is None:
        raise SystemExit('Run root has not reached ClickHouse yet; retry after the exporter flushes')

    def write(name, data):
        target = out / name
        descriptor = os.open(str(target), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(descriptor, 'wb') as handle:
            handle.write(data)
            if hasattr(os, 'fchmod'):
                os.fchmod(handle.fileno(), 0o600)

    write('spans.jsonl', ''.join(json.dumps(span, ensure_ascii=False) + '\n' for span in spans).encode())
    token = subprocess.check_output(['docker', 'exec', 'tianmu-staging-redis-1', 'sh', '-c',
        'export REDISCLI_AUTH="$(cat /run/secrets/redis-password)"; exec redis-cli -n 1 --raw GET 10001'], timeout=30).decode().strip()
    if not token or token == '(nil)':
        raise SystemExit('The dedicated acceptance account must be logged in first')

    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def fetch(path):
        request = urllib.request.Request('http://127.0.0.1:18202' + path, headers={'Authorization': 'Bearer ' + token})
        with opener.open(request, timeout=15) as response:
            return response.read()

    artifacts = [json.loads(line) for line in mysql("SELECT JSON_OBJECT('artifactId',artifact_id,'status',status,'sizeBytes',size_bytes,'sha256',content_sha256) FROM agent_artifact WHERE run_id='" + run_id + "' AND media_type='text/html';")]
    saved_reports = []
    for artifact in artifacts:
        artifact_id = validate_artifact_id(artifact.get('artifactId'))
        html = fetch('/api/agent/runs/' + run_id + '/reports/' + artifact_id)
        if len(html) != artifact['sizeBytes'] or hashlib.sha256(html).hexdigest() != artifact['sha256']:
            raise SystemExit('Persisted report integrity mismatch')
        report_name = f'report-{artifact_id}.html'
        write(report_name, html)
        saved_reports.append(report_name)

    details = out / 'details'
    details.mkdir(mode=0o700, exist_ok=True)
    os.chmod(str(details), 0o700)
    refs = set()
    failures = 0
    for span in spans:
        attrs = span.get('attributes', {})
        for name, ref in attrs.items():
            if name.startswith('detail.') and name.endswith('_state') and ref == 'CAPTURE_FAILED': failures += 1
            if not name.startswith('detail.') or not name.endswith('_ref') or not ref or ref == 'UNAVAILABLE' or ref in refs: continue
            span_id, direction, size, digest = validate_ref(ref)
            body = fetch(f'/api/agent/runs/{run_id}/trace-payloads/{span_id}/{direction}/{size}/{digest}')
            if len(body) != size or hashlib.sha256(body).hexdigest() != digest: raise SystemExit('Trace detail integrity mismatch')
            key = hashlib.sha256((run_id + '/' + span_id + '/' + direction + '/' + digest).encode()).hexdigest()
            write('details/td_' + key + '.json', body)
            refs.add(ref)

    attrs = root.get('attributes', {})
    summary = {'runId': run_id, 'traceId': trace_id, 'status': snapshot['status'],
        'steps': snapshot['steps'], 'modelCalls': snapshot['totalModelCalls'], 'durationMs': round(root['durationNanos'] / 1000000, 2),
        'spanCount': len(spans), 'nodeTypes': dict(Counter(span.get('attributes', {}).get('node.type', 'UNKNOWN') for span in spans)),
        'tools': sorted(set(span['attributes']['tool.name'] for span in spans if span.get('attributes', {}).get('tool.name'))),
        'inputTokens': attrs.get('usage.input_tokens'), 'outputTokens': attrs.get('usage.output_tokens'),
        'detailSnapshots': len(refs), 'captureFailures': failures, 'persistedReports': artifacts, 'savedReportFiles': saved_reports, 'credentialsPrinted': False}
    write('summary.json', json.dumps(summary, ensure_ascii=False, indent=2).encode())
    print(json.dumps(summary, ensure_ascii=False))
    if failures: raise SystemExit(1)


if __name__ == '__main__':
    main()
