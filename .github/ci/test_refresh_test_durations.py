"""Run with python3 -m unittest discover -s .github/ci -p 'test_refresh_test_durations.py'."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name('refresh-test-durations.py').resolve()
LOG = """2026-12-29T17:04:01.0000000Z [INFO] Running io.floci.aws.config.AwsEndpointSpoofingHandshakeTest
2026-12-29T17:04:09.0000000Z [INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 48.2 s -- in io.floci.aws.config.AwsEndpointSpoofingHandshakeTest
2026-12-29T17:04:09.0000000Z [INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.004 s -- in io.floci.aws.config.TinyTest
2026-12-29T17:05:00.0000000Z [ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 7.5 s <<< FAILURE! -- in io.floci.aws.services.s3.S3Test
2026-12-29T17:05:00.0000000Z [ERROR] Tests run: 2, Failures: 1, Errors: 0, Skipped: 0, Time elapsed: 7.5 s <<< FAILURE! -- in io.floci.aws.services.s3.S3Test
2026-12-29T17:05:01.0000000Z [ERROR] Tests run: 1, Failures: 0, Errors: 1, Skipped: 0, Time elapsed: 0 s <<< FAILURE! -- in JUnit Jupiter
2026-12-29T17:05:02.0000000Z [INFO] Results:
"""


class RefreshTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.log = self.root / 'shard-1.log'
        self.log.write_text(LOG)

    def run_script(self, *extra):
        return subprocess.run([sys.executable, str(SCRIPT), 'https://example.test/run/1', 'abc123',
                               str(self.log), *extra], capture_output=True, text=True)

    def test_keeps_every_class_rounded_up_once_and_records_its_source(self):
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stderr)
        document = json.loads(result.stdout)
        self.assertEqual({'io/floci/aws/config/AwsEndpointSpoofingHandshakeTest': 49,
                          'io/floci/aws/config/TinyTest': 1,
                          'io/floci/aws/services/s3/S3Test': 8}, document['seconds'])
        self.assertEqual({'run': 'https://example.test/run/1', 'head_sha': 'abc123', 'recorded_suites': 3,
                          'threshold_seconds': 0.0, 'note': '1 shard logs; every class above the threshold, '
                          'rounded up to whole seconds'}, document['source'])

    def test_threshold_keeps_only_the_slower_classes(self):
        result = self.run_script('--threshold', '5')
        self.assertEqual(['io/floci/aws/config/AwsEndpointSpoofingHandshakeTest', 'io/floci/aws/services/s3/S3Test'],
                         sorted(json.loads(result.stdout)['seconds']))

    def test_a_log_without_classes_is_an_error(self):
        self.log.write_text('no tests here\n')
        result = self.run_script()
        self.assertEqual(2, result.returncode)
        self.assertEqual('', result.stdout)


if __name__ == '__main__':
    unittest.main()
