"""Dependency retries must not turn compile or test failures into passing gates."""

import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import maven_compile


class MavenCompileTest(unittest.TestCase):
    def run_responses(self, responses):
        calls = []
        delays = []
        output = io.StringIO()
        pending = iter(responses)

        def runner(command, stream):
            calls.append(list(command))
            status, log = next(pending)
            stream.write(log)
            return status, log

        result = maven_compile.compile_with_retry(
            runner=runner, sleeper=delays.append, output=output, rng=lambda: 0.0
        )
        return result, calls, delays, output.getvalue()

    def test_success_compiles_once_with_the_original_goal_and_negative_cache_refresh(self):
        result, calls, delays, _ = self.run_responses([(0, "compiled\n")])
        self.assertEqual(0, result)
        self.assertEqual([["./mvnw", "-U", "test-compile", "-B"]], calls)
        self.assertEqual([], delays)

    def test_explicit_transient_transfers_retry_without_discarding_the_error_log(self):
        for status in (429, 502, 503, 504):
            with self.subTest(status=status):
                log = f"Could not transfer artifact example:jar:1 from/to central: HTTP Status: {status}\n"
                result, calls, delays, output = self.run_responses([(1, log), (0, "compiled\n")])
                self.assertEqual(0, result)
                self.assertEqual(2, len(calls))
                self.assertEqual([30], delays)
                self.assertIn(log, output)
                self.assertIn("compiled", output)
                self.assertTrue(all(call == calls[0] for call in calls))

    def test_http_client_status_code_spelling_is_also_recognized(self):
        result, calls, delays, _ = self.run_responses([
            (1, "Could not transfer artifact example:jar:1: status code: 429, reason phrase: Too Many Requests\n"),
            (0, "compiled\n"),
        ])
        self.assertEqual(0, result)
        self.assertEqual(2, len(calls))
        self.assertEqual([30], delays)

    def test_a_permanently_missing_artifact_fails_without_retry(self):
        for log in (
            "Could not find artifact example:jar:1 in central\n",
            "Could not transfer artifact example:jar:1: HTTP Status: 404\n",
        ):
            with self.subTest(log=log):
                result, calls, delays, _ = self.run_responses([(17, log)])
                self.assertEqual(17, result)
                self.assertEqual(1, len(calls))
                self.assertEqual([], delays)

    def test_compile_and_test_failures_are_not_retried_even_after_a_transient_warning(self):
        warning = "Could not transfer artifact example:jar:1: HTTP Status: 429\n"
        for failure in ("COMPILATION ERROR", "Compilation failure", "There are test failures"):
            with self.subTest(failure=failure):
                result, calls, delays, _ = self.run_responses([(23, warning + failure)])
                self.assertEqual(23, result)
                self.assertEqual(1, len(calls))
                self.assertEqual([], delays)

    def test_an_http_status_in_an_unrelated_message_is_not_a_transfer_retry(self):
        result, calls, delays, _ = self.run_responses([(31, "Expected HTTP Status: 429 but received 200\n")])
        self.assertEqual(31, result)
        self.assertEqual(1, len(calls))
        self.assertEqual([], delays)

    def test_exhausted_transfers_preserve_the_final_failure(self):
        log = "Could not transfer artifact example:jar:1: HTTP Status: 429\n"
        result, calls, delays, _ = self.run_responses([(3, log), (5, log), (7, log), (9, log), (71, log)])
        self.assertEqual(71, result)
        self.assertEqual(5, len(calls))
        self.assertEqual([30, 90, 180, 300], delays)

    def test_each_wait_is_lengthened_by_up_to_half_so_jobs_that_failed_together_spread_out(self):
        log = "Could not transfer artifact example:jar:1: HTTP Status: 429\n"
        for fraction, expected in ((0.0, [30, 90, 180, 300]), (1.0, [45, 135, 270, 450])):
            with self.subTest(fraction=fraction):
                delays = []
                result = maven_compile.maven_with_retry(
                    ["./mvnw"], runner=lambda command, stream: (4, log),
                    sleeper=delays.append, output=io.StringIO(), rng=lambda: fraction,
                )
                self.assertEqual(4, result)
                self.assertEqual(expected, delays)

    def test_the_default_jitter_stays_within_the_documented_bounds(self):
        log = "Could not transfer artifact example:jar:1: HTTP Status: 429\n"
        delays = []
        maven_compile.maven_with_retry(
            ["./mvnw"], runner=lambda command, stream: (4, log),
            sleeper=delays.append, output=io.StringIO(),
        )
        self.assertEqual(len(maven_compile.BACKOFF_SECONDS), len(delays))
        for base, delay in zip(maven_compile.BACKOFF_SECONDS, delays):
            self.assertGreaterEqual(delay, base)
            self.assertLessEqual(delay, round(base * (1 + maven_compile.JITTER_FRACTION)))

    def test_the_announced_wait_is_the_one_slept(self):
        log = "Could not transfer artifact example:jar:1: HTTP Status: 429\n"
        responses = iter([(1, log), (0, "compiled\n")])
        delays = []
        output = io.StringIO()
        maven_compile.maven_with_retry(
            ["./mvnw"], runner=lambda command, stream: next(responses),
            sleeper=delays.append, output=output, rng=lambda: 0.5,
        )
        self.assertEqual([38], delays)
        self.assertIn("retrying Maven in 38s (attempt 2/5)", output.getvalue())

    def run_throttled(self, **options):
        log = "Could not transfer artifact example:jar:1: HTTP Status: 429\n"
        now = [0]
        calls = []
        delays = []
        output = io.StringIO()

        def runner(command, stream):
            calls.append(list(command))
            now[0] += 60
            return 7, log

        def sleeper(delay):
            delays.append(delay)
            now[0] += delay

        result = maven_compile.maven_with_retry(
            ["./mvnw"], runner=runner, sleeper=sleeper, output=output,
            rng=lambda: 0.0, clock=lambda: now[0], **options,
        )
        return result, calls, delays, output.getvalue()

    def test_a_budget_ends_the_retries_before_a_wait_would_pass_it(self):
        result, calls, delays, output = self.run_throttled(budget=200)
        self.assertEqual(7, result)
        self.assertEqual(2, len(calls))
        self.assertEqual([30], delays)
        self.assertIn("a 90s wait would pass the 200s retry budget; not retrying", output)

    def test_a_budget_the_schedule_fits_changes_nothing(self):
        result, calls, delays, output = self.run_throttled(budget=10_000)
        self.assertEqual(7, result)
        self.assertEqual(5, len(calls))
        self.assertEqual([30, 90, 180, 300], delays)
        self.assertNotIn("retry budget", output)

    def test_a_zero_budget_never_retries(self):
        result, calls, delays, output = self.run_throttled(budget=0)
        self.assertEqual(7, result)
        self.assertEqual(1, len(calls))
        self.assertEqual([], delays)
        self.assertIn("not retrying", output)

    def test_the_budget_variable_is_a_whole_number_of_seconds_or_absent(self):
        name = maven_compile.BUDGET_VARIABLE
        self.assertIsNone(maven_compile.retry_budget({}))
        self.assertIsNone(maven_compile.retry_budget({name: "  "}))
        self.assertEqual(300, maven_compile.retry_budget({name: "300"}))
        self.assertEqual(0, maven_compile.retry_budget({name: "0"}))
        for value in ("abc", "-5", "1.5", "5m"):
            with self.subTest(value=value):
                with self.assertRaises(ValueError):
                    maven_compile.retry_budget({name: value})

    def test_cli_reads_the_budget_from_the_environment(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fake = root / "mvnw"
            fake.write_text(
                "#!/usr/bin/env python3\n"
                "import sys\n"
                "from pathlib import Path\n"
                "with Path('calls.txt').open('a') as calls:\n"
                "    calls.write('call\\n')\n"
                "print('Could not transfer artifact example:jar:1: HTTP Status: 429')\n"
                "sys.exit(9)\n"
            )
            fake.chmod(0o700)
            script = str(Path(maven_compile.__file__).resolve())
            environment = {**os.environ, maven_compile.BUDGET_VARIABLE: "0"}
            result = subprocess.run(
                [sys.executable, script], cwd=root, env=environment,
                capture_output=True, text=True, timeout=5,
            )
            self.assertEqual(9, result.returncode)
            self.assertEqual(["call"], (root / "calls.txt").read_text().split())
            self.assertIn("not retrying", result.stdout)

    def test_cli_rejects_a_malformed_budget_before_running_maven(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fake = root / "mvnw"
            fake.write_text("#!/usr/bin/env python3\nfrom pathlib import Path\nPath('ran').write_text('x')\n")
            fake.chmod(0o700)
            script = str(Path(maven_compile.__file__).resolve())
            environment = {**os.environ, maven_compile.BUDGET_VARIABLE: "five minutes"}
            result = subprocess.run(
                [sys.executable, script], cwd=root, env=environment,
                capture_output=True, text=True, timeout=5,
            )
            self.assertEqual(2, result.returncode)
            self.assertIn(maven_compile.BUDGET_VARIABLE, result.stderr)
            self.assertFalse((root / "ran").exists())

    def test_real_child_process_output_and_arguments_survive_a_retry(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            history = root / "calls.json"
            fake = root / "fake_maven.py"
            fake.write_text(
                "import json, sys\n"
                "from pathlib import Path\n"
                "p = Path(sys.argv[1])\n"
                "calls = json.loads(p.read_text()) if p.exists() else []\n"
                "calls.append(sys.argv[2:])\n"
                "p.write_text(json.dumps(calls))\n"
                "if len(calls) == 1:\n"
                "    print('Could not transfer artifact example:jar:1: HTTP Status: 429')\n"
                "    sys.exit(7)\n"
                "print('compiled')\n"
            )
            output = io.StringIO()
            delays = []
            result = maven_compile.compile_with_retry(
                [sys.executable, str(fake), str(history)],
                sleeper=delays.append,
                output=output,
                rng=lambda: 0.0,
            )
            self.assertEqual(0, result)
            self.assertEqual([["-U", "test-compile", "-B"]] * 2, json.loads(history.read_text()))
            self.assertEqual([30], delays)
            self.assertIn("HTTP Status: 429", output.getvalue())
            self.assertIn("compiled", output.getvalue())

    def test_install_retries_the_observed_bom_transfer_without_changing_goals(self):
        command = [
            "./mvnw", "-U", "-f", "compatibility-tests/clock/pom.xml",
            "clean", "install", "-B", "-ntp",
        ]
        calls = []
        delays = []
        responses = iter([
            (1, "Non-resolvable import POM: Could not transfer artifact "
             "io.quarkus.platform:quarkus-bom:pom:4.0.1 from/to central: HTTP Status: 429\n"),
            (0, "Tests run: 4, Failures: 0, Errors: 0\nBUILD SUCCESS\n"),
        ])

        def runner(arguments, output):
            calls.append(list(arguments))
            return next(responses)

        result = maven_compile.maven_with_retry(
            command, runner=runner, sleeper=delays.append, output=io.StringIO(), rng=lambda: 0.0
        )
        self.assertEqual(0, result)
        self.assertEqual([command, command], calls)
        self.assertEqual([30], delays)

    def test_cli_passes_fixture_goals_and_preserves_a_real_test_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            history = root / "calls.json"
            fake = root / "mvnw"
            fake.write_text(
                "#!/usr/bin/env python3\n"
                "import json, sys\n"
                "from pathlib import Path\n"
                "Path('calls.json').write_text(json.dumps(sys.argv[1:]))\n"
                "print('Could not transfer artifact example:jar:1: HTTP Status: 429')\n"
                "print('There are test failures')\n"
                "sys.exit(23)\n"
            )
            fake.chmod(0o700)
            arguments = ["-f", "compatibility-tests/clock/pom.xml", "clean", "install", "-B", "-ntp"]
            result = subprocess.run(
                [sys.executable, str(Path(maven_compile.__file__).resolve()), *arguments],
                cwd=root, capture_output=True, text=True, timeout=5,
            )
            self.assertEqual(23, result.returncode)
            self.assertEqual(["-U", *arguments], json.loads(history.read_text()))
            self.assertIn("There are test failures", result.stdout)
            self.assertNotIn("retrying", result.stdout)


if __name__ == "__main__":
    unittest.main()
