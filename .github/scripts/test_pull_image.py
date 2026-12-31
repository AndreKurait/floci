"""A registry's bad moment is waited out, and every other failure of a pull is told at once."""
import io
import subprocess
import unittest
from contextlib import redirect_stderr
from unittest.mock import Mock, call, patch

import pull_image

IMAGE = "ghcr.io/example/floci@sha256:5030000000000000000000000000000000000000000000000000000000000502"
PULL = call(["docker", "pull", "--quiet", IMAGE], text=True, capture_output=True, timeout=240)
LAYER_NOT_FOUND = (
    "failed to copy: httpReadSeeker: failed open: could not fetch content descriptor sha256:aef97c4f5d20 "
    "(application/vnd.oci.image.layer.v1.tar+gzip) from remote: not found\n"
)
DENIED = (
    f"Error response from daemon: unexpected status from HEAD request to https://ghcr.io/v2/{IMAGE}: 403 Forbidden\n"
)


def answer(stderr=""):
    return Mock(returncode=1 if stderr else 0, stdout="", stderr=stderr)


class PullImageTest(unittest.TestCase):
    def pull(self, *answers, entry=lambda: pull_image.pull(IMAGE)):
        told = io.StringIO()
        with patch.object(pull_image.subprocess, "run", side_effect=answers) as self.run_docker, \
                patch.object(pull_image.time, "sleep") as sleep, redirect_stderr(told):
            try:
                return entry()
            finally:
                self.told = told.getvalue()
                self.waits = [waited.args[0] for waited in sleep.call_args_list]

    def test_a_registry_in_trouble_is_asked_again(self):
        for trouble in (
            LAYER_NOT_FOUND,
            "Error response from daemon: manifest unknown\n",
            "Error response from daemon: received unexpected HTTP status: 500 Internal Server Error\n",
            f"unexpected status from HEAD request to https://ghcr.io/v2/{IMAGE}: 503 Service Unavailable\n",
            "net/http: request canceled (Client.Timeout exceeded while awaiting headers)\n",
            "dial tcp 192.0.2.1:443: i/o timeout\n",
            "context deadline exceeded\n",
        ):
            with self.subTest(trouble=trouble):
                self.pull(answer(trouble), answer())
                self.assertEqual([PULL, PULL], self.run_docker.call_args_list)
                self.assertEqual([5], self.waits)
                self.assertIn(trouble.strip(), self.told)

    def test_the_fourth_try_is_the_last_and_its_failure_is_the_one_told(self):
        last = "Error response from daemon: manifest unknown\n"
        with self.assertRaises(subprocess.CalledProcessError) as failed:
            self.pull(answer(LAYER_NOT_FOUND), answer(LAYER_NOT_FOUND), answer(LAYER_NOT_FOUND), answer(last))
        self.assertEqual([5, 15, 30], self.waits)
        self.assertEqual(last, failed.exception.stderr)

    def test_any_other_failure_is_not_tried_again(self):
        for failure in (
            DENIED,
            "Error response from daemon: Head https://ghcr.io/v2/example/floci/manifests/1: unauthorized\n",
            "failed to register layer: write /usr/lib/jvm/lib/modules: no space left on device\n",
        ):
            with self.subTest(failure=failure):
                with self.assertRaises(subprocess.CalledProcessError) as failed:
                    self.pull(answer(failure))
                self.assertEqual([], self.waits)
                self.assertEqual(failure, failed.exception.stderr)

    def test_a_pull_that_hangs_is_cut_off_and_not_tried_again(self):
        with self.assertRaises(subprocess.TimeoutExpired):
            self.pull(subprocess.TimeoutExpired("docker", 240))
        self.assertEqual([], self.waits)

    def test_the_platform_is_handed_on(self):
        self.pull(answer(), entry=lambda: pull_image.pull(IMAGE, "linux/amd64"))
        self.assertEqual(["docker", "pull", "--quiet", "--platform", "linux/amd64", IMAGE],
                         self.run_docker.call_args.args[0])

    def test_the_command_ends_with_dockers_own_words_and_status(self):
        with patch.object(pull_image.sys, "argv", ["pull_image.py", IMAGE]):
            self.assertEqual(1, self.pull(answer(DENIED), entry=pull_image.main))
            self.assertEqual(DENIED, self.told)
            self.assertEqual(0, self.pull(answer(), entry=pull_image.main))


if __name__ == "__main__":
    unittest.main()
