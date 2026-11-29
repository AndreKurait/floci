"""Start a private recording on one explicitly identified, same-user Java process."""
import argparse
import json
import os
from pathlib import Path
import subprocess

os.umask(0o077)
parser = argparse.ArgumentParser()
parser.add_argument("--pid", type=int, required=True)
parser.add_argument("--output", type=Path, required=True)
args = parser.parse_args()
process = Path("/proc") / str(args.pid)
status = process.joinpath("status").read_text()
uid = int(next(line for line in status.splitlines() if line.startswith("Uid:")).split()[1])
if uid != os.geteuid():
    raise SystemExit("Refusing to attach to a process owned by another user.")
mask = int(next(line for line in status.splitlines() if line.startswith("Umask:")).split()[1], 8)
if mask & 0o077 != 0o077:
    raise SystemExit("The selected JVM must use a private 077 umask for its recording.")
executable = process.joinpath("exe").resolve()
if executable.name != "java":
    raise SystemExit("The explicitly selected process is not Java.")
output = args.output.resolve()
if not output.parent.exists():
    output.parent.mkdir(parents=True)
    output.parent.chmod(0o700)
directory = output.parent.stat()
if directory.st_uid != os.geteuid() or directory.st_mode & 0o077:
    raise SystemExit("The recording directory must be owned by this user and private (0700).")
if output.exists():
    raise SystemExit("Refusing to overwrite an existing recording.")
manifest = output.with_suffix(".ownership.json")
if manifest.exists():
    raise SystemExit("Refusing to overwrite an existing ownership record.")
record = {
    "pid": args.pid,
    "uid": uid,
    "processStartTicks": process.joinpath("stat").read_text().rsplit(")", 1)[1].split()[19],
    "executable": str(executable),
    "recording": str(output),
    "scope": "Private profiling; no baseline or optimization claim.",
}
manifest.write_text(json.dumps(record, indent=2) + "\n")
manifest.chmod(0o600)
command = [
    str(executable.parent / "jcmd"), str(args.pid), "JFR.start",
    "name=floci-private-profile", "settings=profile",
    "filename=" + str(output), "dumponexit=true", "maxsize=256M",
]
result = subprocess.run(command, capture_output=True, text=True, timeout=30)
record["attachExitCode"] = result.returncode
record["attachOutput"] = result.stdout + result.stderr
manifest.write_text(json.dumps(record, indent=2) + "\n")
manifest.chmod(0o600)
if result.returncode != 0 or "Started recording" not in result.stdout:
    raise SystemExit("Recording start was not confirmed; inspect the private ownership record.")
print("Recording start confirmed. After JVM exit, chmod the dump to 0600 and verify it with jfr summary.")
