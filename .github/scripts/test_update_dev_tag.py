"""The dev tag waits for a registry that fails to answer, and is moved by one try."""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import textwrap
import unittest

WORKFLOW = Path(__file__).resolve().parents[1] / "workflows" / "fork-dev-image.yml"
IMAGE = "ghcr.io/andrekurait/floci@sha256:0a"
NOT_FOUND = f"ERROR: {IMAGE}: not found"
# Each stands in for a command of the step: it notes its arguments and gives the answer that is next.
STAND_IN = """#!/bin/bash
echo "$(basename "$0") $*" >> "$CALLS/calls"
[[ "$(basename "$0")" == docker ]] || exit 0
answer="$(ls "$CALLS"/answer-* | head -n 1)"
output="$(cat "$answer")"
rm "$answer"
echo "$output" >&2
[[ "$output" == moved ]]
"""


def step():
    named = WORKFLOW.read_text().split("- name: Point dev at the tested image\n", 1)[1]
    return textwrap.dedent(re.search(r"        run: \|\n(.*?)\n\n", named, re.S).group(1))


class UpdateDevTagTest(unittest.TestCase):
    MOVE = f"docker buildx imagetools create --progress plain --tag ghcr.io/andrekurait/floci:dev {IMAGE}"

    def move(self, *answers):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            for name in ("docker", "gh", "sleep"):
                (work / name).write_text(STAND_IN)
                (work / name).chmod(0o755)
            (work / "summary").touch()
            for number, answer in enumerate(answers):
                (work / f"answer-{number}").write_text(answer)
            (work / "step.sh").write_text(step())
            done = subprocess.run(
                ["bash", "-e", work / "step.sh"], text=True, capture_output=True, timeout=30,
                env={"PATH": f"{work}:{os.environ['PATH']}", "CALLS": directory, "IMAGE": IMAGE, "RUN_NUMBER": "7",
                     "SOURCE_SHA": "0a", "GITHUB_REPOSITORY": "o/r", "GITHUB_STEP_SUMMARY": str(work / "summary")},
            )
            self.calls = [call for call in (work / "calls").read_text().splitlines() if not call.startswith("gh ")]
            self.told = done.stdout + done.stderr
            self.summary = (work / "summary").read_text()
            return done.returncode

    def test_a_registry_that_answers_moves_the_tag_at_once(self):
        self.assertEqual(0, self.move("moved"), self.told)
        self.assertEqual([self.MOVE], self.calls)
        self.assertIn(IMAGE, self.summary)

    def test_a_failed_read_is_tried_again(self):
        for trouble in (
            NOT_FOUND,
            "ERROR: unexpected status from HEAD request to https://ghcr.io/v2/a: 503 Service Unavailable",
            "#1 copying sha256:0b from a to b\nERROR: failed to copy: i/o timeout",
        ):
            with self.subTest(trouble=trouble):
                self.assertEqual(0, self.move(trouble, "moved"), self.told)
                self.assertEqual([self.MOVE, "sleep 5", self.MOVE], self.calls)
                self.assertIn(trouble, self.told)

    def test_the_fourth_failure_ends_it_in_the_registrys_words(self):
        self.assertEqual(1, self.move(NOT_FOUND, NOT_FOUND, NOT_FOUND, "ERROR: manifest unknown"))
        self.assertEqual([self.MOVE, "sleep 5", self.MOVE, "sleep 15", self.MOVE, "sleep 30", self.MOVE], self.calls)
        self.assertTrue(self.told.endswith("ERROR: manifest unknown\n"), self.told)
        self.assertEqual("", self.summary)

    def test_a_failed_move_and_a_refusal_are_not_tried_again(self):
        for failure in (
            "#1 0.994 pushing sha256:0a to ghcr.io/andrekurait/floci:dev\nERROR: 404 Not Found",
            "ERROR: unexpected status from HEAD request to https://ghcr.io/v2/a: 403 Forbidden",
        ):
            with self.subTest(failure=failure):
                self.assertEqual(1, self.move(failure))
                self.assertEqual([self.MOVE], self.calls)


if __name__ == "__main__":
    unittest.main()
