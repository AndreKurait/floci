"""Run run-nightly-checks.sh with a fake mvnw and timeout; never start Maven or a test JVM."""
import os
from pathlib import Path
import subprocess
import tempfile
import time
import unittest

SCRIPT = Path(os.environ.get("RUN_NIGHTLY_SCRIPT_UNDER_TEST",
                             Path(__file__).resolve().parent / "run-nightly-checks.sh"))
PREFIX = "io/floci/aws/services/"
CLASSES = [PREFIX + "msk/" + name + "DockerNightlyIntegrationTest"
           for name in ("Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot")]

# A stand-in for ./mvnw: it "runs" the classes of the includesFile in order and writes the report each finished class
# leaves. A class named in FAKE_HANG makes it stop there as NightlyClassWatchdog does: it writes nightly-hung-class.txt
# and exits with a failure. FAKE_QUIET makes it finish every class and then report the run as gone quiet. FAKE_STATUS
# is the exit status of a pass that hangs nowhere.
FAKE_MVNW = r"""#!/bin/sh
for arg in "$@"; do
    case "$arg" in -Dsurefire.includesFile=*) list="${arg#*=}" ;; esac
done
echo "mvnw $*" >> "$FAKE_CALLS"
mkdir -p "$SUREFIRE_REPORTS"
while IFS= read -r entry; do
    name="$(echo "$entry" | tr / .)"
    for hung in $FAKE_HANG; do
        if [ "$hung" = "$entry" ]; then
            printf 'class=%s\nreason=ran too long\n\nThread dump:\n' "$name" > "$SUREFIRE_REPORTS/nightly-hung-class.txt"
            exit 1
        fi
    done
    echo "Tests run: 1, Failures: 0" > "$SUREFIRE_REPORTS/$name.txt"
done < "$list"
if [ -n "${FAKE_QUIET:-}" ]; then
    printf 'class=none\nreason=no test reported\n' > "$SUREFIRE_REPORTS/nightly-hung-class.txt"
    exit 1
fi
exit "${FAKE_STATUS:-0}"
"""

# A stand-in for coreutils timeout: it logs its own arguments, then runs the command, or ends as a timeout does.
FAKE_TIMEOUT = r"""#!/bin/sh
echo "timeout $*" >> "$FAKE_CALLS"
[ -z "${FAKE_TIMEOUT_STATUS:-}" ] || exit "$FAKE_TIMEOUT_STATUS"
shift 2
exec "$@"
"""


def dotted(entry):
    return entry.replace("/", ".")


class RunNightlyChecksTest(unittest.TestCase):
    def run_script(self, classes=CLASSES, **extra):
        root = Path(self.enterContext(tempfile.TemporaryDirectory(prefix="run-nightly-checks-test-")))
        binary = root / "bin"
        binary.mkdir()
        for name, body in (("mvnw", FAKE_MVNW), ("timeout", FAKE_TIMEOUT)):
            (binary / name).write_text(body)
            (binary / name).chmod(0o755)
        (root / "nightly.txt").write_text("".join(entry + "\n" for entry in classes))
        (root / "calls").touch()
        env = {**os.environ, "PATH": str(binary) + os.pathsep + os.environ["PATH"],
               "MVNW": str(binary / "mvnw"), "FAKE_CALLS": str(root / "calls"),
               "SUREFIRE_REPORTS": str(root / "target/surefire-reports"),
               "JOB_TIMEOUT_MINUTES": "60", "JOB_STARTED": str(int(time.time())),
               "CLASS_TIMEOUT_MINUTES": "20", "MAVEN_OFFLINE": "-o"}
        env.update(extra)
        for variable in ("FAKE_HANG", "FAKE_QUIET", "FAKE_STATUS", "FAKE_TIMEOUT_STATUS"):
            env.setdefault(variable, "")
        result = subprocess.run(["bash", str(SCRIPT)], cwd=root, env=env, capture_output=True, text=True,
                                timeout=60)
        return Outcome(root, result)

    def test_aGroupWithNoHangRunsOnceAndSucceeds(self):
        outcome = self.run_script()

        self.assertEqual(0, outcome.result.returncode, outcome.result.stderr)
        self.assertEqual(1, len(outcome.mvnw_calls()))
        self.assertEqual(CLASSES, outcome.pass_list(1))
        self.assertEqual("", (outcome.root / "nightly-hung.txt").read_text())
        self.assertNotIn("::error", outcome.result.stdout)

    def test_theRunPassesEachLimitToMavenAndWrapsItInTimeout(self):
        outcome = self.run_script(JOB_STARTED=str(int(time.time()) - 600))

        (call,) = outcome.mvnw_calls()
        budget = int(call.split("-Dsurefire.timeout=")[1].split()[0])
        self.assertTrue(60 * 60 - 600 - 600 - 10 <= budget <= 60 * 60 - 600 - 600 + 1, budget)
        self.assertIn("surefire:test -B -o", call)
        self.assertIn("-Dsurefire.includesFile=" + str(outcome.root / "nightly-pass-1.txt"), call)
        self.assertIn("-DfailIfNoTests=true", call)
        self.assertIn("-Dnightly.checks.enabled=true", call)
        self.assertIn("-Dnightly.class.timeout.minutes=20", call)
        (wrapper,) = outcome.timeout_calls()
        self.assertTrue(wrapper.startswith("timeout --kill-after=60 " + str(budget + 90) + " "), wrapper)

    def test_noClassLimitIsPassedAsZero(self):
        outcome = self.run_script(CLASS_TIMEOUT_MINUTES="")

        (call,) = outcome.mvnw_calls()
        self.assertIn("-Dnightly.class.timeout.minutes=0", call)

    def test_aHungClassIsNamedAndTheRestOfTheGroupRunsWithoutIt(self):
        outcome = self.run_script(FAKE_HANG=CLASSES[1])

        self.assertEqual(1, outcome.result.returncode)
        self.assertEqual(2, len(outcome.mvnw_calls()))
        self.assertEqual(CLASSES[2:], outcome.pass_list(2))
        self.assertEqual(dotted(CLASSES[1]) + "\n", (outcome.root / "nightly-hung.txt").read_text())
        self.assertIn("::error title=Nightly check hung::" + dotted(CLASSES[1]) + ": ran too long",
                      outcome.result.stdout)
        dump = outcome.root / "target/surefire-reports/nightly-hung-class-1.txt"
        self.assertTrue(dump.read_text().startswith("class=" + dotted(CLASSES[1])))
        self.assertFalse((outcome.root / "target/surefire-reports/nightly-hung-class.txt").exists())
        for finished in (CLASSES[0], CLASSES[2], CLASSES[5]):
            self.assertTrue((outcome.root / "target/surefire-reports" / (dotted(finished) + ".txt"))
                            .exists(), finished)

    def test_aGroupThatKeepsHangingStopsAfterThreePasses(self):
        outcome = self.run_script(FAKE_HANG=" ".join([CLASSES[1], CLASSES[3], CLASSES[5]]))

        self.assertEqual(1, outcome.result.returncode)
        self.assertEqual(3, len(outcome.mvnw_calls()))
        self.assertEqual(CLASSES[2:], outcome.pass_list(2))
        self.assertEqual(CLASSES[4:], outcome.pass_list(3))
        self.assertEqual([dotted(CLASSES[1]), dotted(CLASSES[3]), dotted(CLASSES[5])],
                         (outcome.root / "nightly-hung.txt").read_text().split())
        self.assertEqual(3, outcome.result.stdout.count("::error title=Nightly check hung::"))

    def test_aRunThatGoesQuietAfterItsLastClassFailsWithNothingLeftToRerun(self):
        outcome = self.run_script(FAKE_QUIET="1")

        self.assertEqual(1, outcome.result.returncode)
        self.assertEqual(1, len(outcome.mvnw_calls()))
        self.assertIn("::error title=Nightly checks went quiet::no test reported", outcome.result.stdout)
        self.assertEqual("none\n", (outcome.root / "nightly-hung.txt").read_text())

    def test_aFailingCheckFailsTheGroupWithoutARerun(self):
        outcome = self.run_script(FAKE_STATUS="1")

        self.assertEqual(1, outcome.result.returncode)
        self.assertEqual(1, len(outcome.mvnw_calls()))
        self.assertNotIn("::error", outcome.result.stdout)

    def test_aMavenThatTheTimeoutHadToStopFailsTheGroupAndIsNotRunAgain(self):
        for status in ("124", "137"):
            with self.subTest(status=status):
                outcome = self.run_script(FAKE_TIMEOUT_STATUS=status)

                self.assertEqual(1, outcome.result.returncode)
                self.assertEqual(0, len(outcome.mvnw_calls()))
                self.assertEqual(1, len(outcome.timeout_calls()))
                self.assertIn("::error title=Nightly checks timed out::", outcome.result.stdout)
                self.assertIn("exit status " + status, outcome.result.stdout)

    def test_aRerunNeedsTimeLeftInTheJob(self):
        # 5 minutes of job, no reserve, 10 seconds spent: 290 seconds are left, enough for a first pass (60) and not
        # for a second (300).
        outcome = self.run_script(FAKE_HANG=CLASSES[1], JOB_TIMEOUT_MINUTES="5", RESERVE_SECONDS="0",
                                  JOB_STARTED=str(int(time.time()) - 10))

        self.assertEqual(1, outcome.result.returncode)
        self.assertEqual(1, len(outcome.mvnw_calls()))
        self.assertIn("::error title=Nightly checks out of time::4 checks did not run", outcome.result.stdout)

    def test_aJobWithNoTimeLeftRunsNothing(self):
        outcome = self.run_script(JOB_TIMEOUT_MINUTES="10", JOB_STARTED=str(int(time.time()) - 3600))

        self.assertEqual(1, outcome.result.returncode)
        self.assertEqual(0, len(outcome.mvnw_calls()))
        self.assertIn("::error title=Nightly checks out of time::6 checks did not run", outcome.result.stdout)

    def test_theJobsTimeoutAndStartAreRequired(self):
        directory = self.enterContext(tempfile.TemporaryDirectory(prefix="run-nightly-checks-test-"))
        env = {key: value for key, value in os.environ.items()
               if key not in ("JOB_TIMEOUT_MINUTES", "JOB_STARTED")}
        result = subprocess.run(["bash", str(SCRIPT)], cwd=directory, env=env, capture_output=True, text=True,
                                timeout=60)

        self.assertNotEqual(0, result.returncode)
        self.assertIn("JOB_TIMEOUT_MINUTES", result.stderr)


class Outcome:
    def __init__(self, root, result):
        self.root = root
        self.result = result
        self.calls = (root / "calls").read_text().splitlines()

    def mvnw_calls(self):
        return [call for call in self.calls if call.startswith("mvnw ")]

    def timeout_calls(self):
        return [call for call in self.calls if call.startswith("timeout ")]

    def pass_list(self, number):
        return (self.root / ("nightly-pass-%d.txt" % number)).read_text().split()


if __name__ == "__main__":
    unittest.main()
