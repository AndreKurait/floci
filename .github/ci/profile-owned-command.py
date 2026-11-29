"""Profile only a launched command's Java descendants; publish numeric summaries only."""
import collections
import json
import os
from pathlib import Path
import subprocess
import sys
import time


def process(pid):
    try:
        root = Path('/proc') / str(pid)
        stat = root.joinpath('stat').read_text().rsplit(')', 1)[1].split()
        return {'pid': pid, 'parent': int(stat[1]), 'start': stat[19],
                'cpuTicks': int(stat[11]) + int(stat[12]),
                'uid': root.stat().st_uid, 'java': root.joinpath('exe').resolve().name == 'java'}
    except (OSError, ValueError, IndexError):
        return None


def descendants(rows, root):
    owned = {root}
    while True:
        expanded = owned | {p for p, v in rows.items() if v['parent'] in owned}
        if expanded == owned:
            return owned
        owned = expanded


def summarize(data):
    # Never copy arbitrary event fields, command lines, environment or thread names.
    counts = collections.Counter()
    methods = collections.Counter()
    numeric = []
    for event in data['recording']['events']:
        kind, values = event['type'], event['values']
        counts[kind] += 1
        if kind == 'jdk.ExecutionSample':
            frames = (values.get('stackTrace') or {}).get('frames', [])
            for frame in frames[:1]:
                method = frame['method']
                methods[method['type']['name'] + '.' + method['name']] += 1
        else:
            row = {'type': kind}
            for key in ['startTime', 'duration', 'jvmUser', 'jvmSystem', 'machineTotal', 'user', 'system', 'gcId', 'sumOfPauses', 'longestPause']:
                value = values.get(key)
                if isinstance(value, (int, float)) or (key in ['startTime', 'duration', 'sumOfPauses', 'longestPause'] and isinstance(value, str)):
                    row[key] = value
            numeric.append(row)
    return {'eventCounts': dict(counts), 'topSampledMethods': methods.most_common(30), 'metrics': numeric}


def main():
    phase, separator, *command = sys.argv[1:]
    assert separator == '--' and phase in ['compile', 'plain'] and command
    os.umask(0o077)
    private = Path('hosted-profile-private') / phase
    public = Path('hosted-profile-public')
    private.mkdir(parents=True, exist_ok=False, mode=0o700)
    public.mkdir(exist_ok=True, mode=0o700)
    start = time.monotonic()
    child = subprocess.Popen(command)
    known = {}
    attachments = []
    samples = []
    while child.poll() is None:
        rows = {}
        for p in Path('/proc').iterdir():
            if p.name.isdigit():
                row = process(int(p.name))
                if row:
                    rows[int(p.name)] = row
        for pid in sorted(descendants(rows, child.pid)):
            row = rows.get(pid)
            if not row or not row['java'] or row['uid'] != os.geteuid():
                continue
            identity = (pid, row['start'])
            samples.append({**row, 'elapsedSeconds': time.monotonic() - start})
            if identity not in known:
                output = private / f'{pid}-{row["start"]}.jfr'
                known[identity] = output
                # Reuse the same-user, private-output, Java executable and umask guard.
                began = time.monotonic() - start
                task = subprocess.Popen([sys.executable, str(Path(__file__).with_name('start-owned-jfr.py')),
                                         '--pid', str(pid), '--output', str(output)],
                                        stdout=(private / f'{pid}.attach.log').open('w'), stderr=subprocess.STDOUT)
                attachments.append((task, pid, began))
        time.sleep(0.1)
    code = child.wait()
    result = {'phase': phase, 'exitCode': code, 'durationSeconds': time.monotonic() - start,
              'samples': samples, 'attachments': [], 'recordings': [],
              'limits': 'Instrumented diagnostic only; not an unprofiled timing comparison or AWS proof. Raw recordings are private and excluded from artifact upload.'}
    for task, pid, began in attachments:
        result['attachments'].append({'pid': pid, 'startedAfterCommandSeconds': began, 'exitCode': task.wait(timeout=35)})
    for (pid, ticks), output in known.items():
        row = {'pid': pid, 'processStartTicks': ticks, 'dumpPresent': output.exists()}
        if output.exists():
            output.chmod(0o600)
            summary = subprocess.run(['jfr', 'summary', str(output)], capture_output=True, text=True)
            row['readable'] = summary.returncode == 0
            dumped = subprocess.run(['jfr', 'print', '--json', '--events',
                'jdk.CPULoad,jdk.GarbageCollection,jdk.GCPhasePause,jdk.ExecutionSample,jdk.ThreadCPULoad', str(output)],
                capture_output=True, text=True)
            row['printExitCode'] = dumped.returncode
            if dumped.returncode == 0:
                row['summary'] = summarize(json.loads(dumped.stdout))
        result['recordings'].append(row)
    (public / (phase + '.json')).write_text(json.dumps(result, indent=2) + '\n')
    return code


if __name__ == '__main__':
    raise SystemExit(main())
