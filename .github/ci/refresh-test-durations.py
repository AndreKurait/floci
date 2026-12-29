#!/usr/bin/env python3
"""Rewrite test-durations.json from one full CI run's shard logs.

Usage: refresh-test-durations.py <run-url> <head-sha> <shard-log>... [--threshold SECONDS] [--out FILE]

Each shard log is the console output of a shard's Run tests step, as GitHub's job logs endpoint gives it:
  gh api repos/OWNER/REPO/actions/jobs/JOB_ID/logs > shard-N.log
A class's seconds are the elapsed time Surefire reports for it, in whichever of its two executions ran it. Classes
whose seconds are above --threshold (default 0: every measured class) are kept, rounded up to whole seconds and
sorted by class path. The source of the timings is recorded beside them. A class missing from the file takes the
median of its lane in partition.sh, so a file that keeps only the slow classes would weigh the fast ones too heavily.

Exit 2 on bad arguments, an unreadable log, or a log that reports no classes.
"""
import json
import math
import os
import re
import sys

SURE = re.compile(r'Tests run: \d+, Failures: \d+, Errors: \d+, Skipped: \d+, '
                  r'Time elapsed: ([\d.]+) s(?: \S+ \S+)? -- in (\S+)')
CLASS = re.compile(r'^[a-z_][\w]*(\.[A-Za-z_]\w*)+$')  # a package and a class: io.floci.Foo


USAGE = 'usage: refresh-test-durations.py <run-url> <head-sha> <shard-log>... [--threshold SECONDS] [--out FILE]'


def usage(message):
    print(f'refresh-test-durations.py: {message}', file=sys.stderr)
    print(USAGE, file=sys.stderr)
    sys.exit(2)


def measured(path, seen):
    """Class path -> seconds for one shard log. A class reported twice keeps its first time."""
    try:
        with open(path, encoding='utf-8', errors='replace') as log:
            text = log.read()
    except OSError as error:
        usage(f'cannot read {path}: {error}')
    found = {}
    for seconds, name in SURE.findall(text):
        if not CLASS.match(name) or '$' in name:
            continue
        cls = name.replace('.', '/')
        if cls in found:
            continue
        found[cls] = float(seconds)
    if not found:
        usage(f'{path} reports no classes')
    for cls, value in found.items():
        if cls in seen and seen[cls] != value:
            print(f'::warning title=refresh-test-durations.py::{cls} is in two logs; keeping {seen[cls]}s',
                  file=sys.stderr)
            continue
        seen.setdefault(cls, value)
    return found


def main(argv):
    threshold = 0.0
    out = None
    args = []
    i = 0
    while i < len(argv):
        if argv[i] == '--threshold' and i + 1 < len(argv):
            threshold = float(argv[i + 1])
            i += 2
        elif argv[i] == '--out' and i + 1 < len(argv):
            out = argv[i + 1]
            i += 2
        else:
            args.append(argv[i])
            i += 1
    if len(args) < 3 or threshold < 0:
        usage('need a run URL, a head SHA and at least one shard log')
    run, head, logs = args[0], args[1], args[2:]
    seen = {}
    for log in logs:
        measured(log, seen)
    seconds = {cls: math.ceil(value) for cls, value in sorted(seen.items()) if value > threshold}
    document = {
        'source': {
            'run': run,
            'head_sha': head,
            'recorded_suites': len(seen),
            'threshold_seconds': threshold,
            'note': f'{len(logs)} shard logs; every class above the threshold, rounded up to whole seconds',
        },
        'seconds': seconds,
    }
    text = json.dumps(document, indent=2) + '\n'
    if out:
        with open(out, 'w', encoding='utf-8') as target:
            target.write(text)
    else:
        sys.stdout.write(text)
    print(f'{len(seconds)} of {len(seen)} classes kept (threshold {threshold:g}s)', file=sys.stderr)


if __name__ == '__main__':
    main(sys.argv[1:])
