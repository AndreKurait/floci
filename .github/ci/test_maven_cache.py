"""One job fills the Maven cache for the others, with every goal they run, and a pull request cannot write a branch's."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / ".github/workflows"
FILL = "maven-cache.yml"
KEY = "maven-all-${{ runner.os }}-${{ hashFiles('pom.xml') }}"
PREFIX = "maven-all-${{ runner.os }}-"
# What a test shard saved before the fill job: short of some goals, so only the fill job may start from it.
SHARD_PREFIX = "maven-${{ runner.os }}-"
WRAPPER = ("~/.m2/wrapper", "maven-wrapper-${{ runner.os }}-${{ hashFiles('.mvn/wrapper/maven-wrapper.properties') }}")
CALL = "uses: ./.github/workflows/" + FILL


def text(name):
    lines = (WORKFLOWS / name).read_text().split("\n")
    return "\n".join(line for line in lines if not line.lstrip().startswith("#"))


def jobs(name):
    """The jobs of a workflow by ID, each as its text."""
    parts = re.split(r"^  ([\w-]+):\n", text(name).split("\njobs:\n", 1)[1], flags=re.MULTILINE)
    return dict(zip(parts[1::2], parts[2::2]))


def steps(job):
    """A job's steps, whose items are indented by four or six spaces."""
    body = re.split(r"^    steps:.*\n", job, maxsplit=1, flags=re.MULTILINE)
    if len(body) < 2:
        return []
    indent = re.match(r" *", body[1]).group()
    return re.split(rf"^(?={indent}- )", body[1], flags=re.MULTILINE)[1:]


def restore_keys(step):
    """A restore step's fallback prefixes, in order, from its one-line or its block form."""
    keys = re.search(r"^ +restore-keys: *(\|\n(?: +[^\s:]*\$\{\{.+\n)+|.+\n)", step, re.MULTILINE).group(1)
    return [line.strip() for line in keys.split("\n") if line.strip() not in ("", "|")]


def workflows():
    return sorted(path.name for path in WORKFLOWS.glob("*.yml"))


def repository_steps(action):
    """(workflow, step) for each step that restores or saves ~/.m2/repository, the image build's own copy aside."""
    for name in workflows():
        for job in jobs(name).values():
            for step in steps(job):
                if f"actions/cache/{action}@" in step and "path: ~/.m2/repository\n" in step \
                        and "key: maven-image-" not in step:
                    yield name, step


class MavenCacheTest(unittest.TestCase):
    def fetch(self):
        return next(step for step in steps(jobs(FILL)["fill"]) if "id: fetch\n" in step)

    def test_only_the_fill_job_saves_the_repository_and_only_after_every_goal_passed(self):
        saves = list(repository_steps("save"))
        self.assertEqual([FILL], [name for name, _ in saves])
        self.assertIn("if: steps.fetch.outcome == 'success'\n", saves[0][1])
        self.assertIn(f"key: {KEY}\n", saves[0][1])

    def test_every_job_restores_the_key_the_fill_job_saves_or_an_older_poms(self):
        restores = list(repository_steps("restore"))
        self.assertLessEqual({FILL, "ci.yml", "checkstyle.yml", "nightly-checks.yml", "compatibility.yml"},
                             {name for name, _ in restores})
        for name, step in restores:
            with self.subTest(workflow=name):
                self.assertIn(f"key: {KEY}\n", step)
                if "lookup-only: true" not in step:
                    self.assertEqual([PREFIX, SHARD_PREFIX] if name == FILL else [PREFIX], restore_keys(step))
        self.assertNotIn("lookup-only: true", "".join(step for name, step in restores if name != FILL))
        # The image build saves a copy of its own and falls back to the shared one.
        image = next(step for step in steps(jobs("build-images.yml")["publish"])
                     if "actions/cache/restore@" in step and "key: maven-image-" in step)
        self.assertEqual(["maven-image-${{ runner.os }}-", PREFIX], restore_keys(image))

    def test_no_other_step_names_the_shards_prefix(self):
        named = [(name, line.strip()) for name in workflows() for line in text(name).split("\n")
                 if re.search(re.escape(SHARD_PREFIX) + r"|\bmaven-Linux-", line)]
        self.assertEqual([(FILL, SHARD_PREFIX)], named)

    def test_the_prune_job_keeps_the_copy_the_fill_job_saves(self):
        prune = jobs("ci.yml")["prune-maven-cache"]
        self.assertIn("KEEP: " + KEY.replace("${{ runner.os }}", "Linux") + "\n", prune)
        self.assertIn("--key " + PREFIX.replace("${{ runner.os }}", "Linux") + " ", prune)

    def test_every_job_restores_the_maven_distribution_the_fill_job_saves(self):
        # The distribution is the same on every architecture, and the fill job runs on one: a key naming it would
        # leave the arm64 jobs a key nothing saves.
        found = {(name, re.search(r"path: (.+)", step).group(1), re.search(r"key: (.+)", step).group(1))
                 for name in workflows() for job in jobs(name).values() for step in steps(job)
                 if "actions/cache/restore@" in step and "path: ~/.m2/wrapper" in step}
        self.assertLessEqual({FILL, "ci.yml", "checkstyle.yml", "nightly-checks.yml", "nightly.yml", "release.yml",
                              "compatibility.yml", "build-images.yml"}, {name for name, _, _ in found})
        self.assertEqual({WRAPPER}, {(path, key) for _, path, key in found})
        saves = [(name, step) for name in workflows() for job in jobs(name).values() for step in steps(job)
                 if "actions/cache/save@" in step and "path: ~/.m2/wrapper" in step]
        self.assertEqual([FILL], [name for name, _ in saves])
        self.assertIn(f"path: {WRAPPER[0]}\n", saves[0][1])
        self.assertIn("key: ${{ steps.maven-wrapper-cache.outputs.cache-primary-key }}\n", saves[0][1])

    def test_the_jobs_that_build_in_parallel_wait_for_it(self):
        for name, job in (("ci.yml", "test"), ("nightly-checks.yml", "checks"), ("fork-dev-next-ci.yml", "checkstyle"),
                          ("fork-dev-next-ci.yml", "ci")):
            with self.subTest(workflow=name, job=job):
                self.assertIn(CALL, jobs(name)["maven-cache"])
                self.assertRegex(jobs(name)[job], r"(?m)^    needs: (?:maven-cache|\[.*\bmaven-cache\b.*\])$")

    def test_it_runs_every_goal_the_readers_run(self):
        fetch = self.fetch()
        for goal in ("maven_compile.py\n", "surefire:test ", "package ", "checkstyle:check ", " clean "):
            self.assertIn(goal, fetch)
        self.assertNotIn("./mvnw", fetch)
        # Surefire fetches its JUnit provider only for a test it finds.
        test = re.search(r"-Dtest=(\w+)", fetch).group(1)
        found = list((ROOT / "src/test/java").rglob(test + ".java"))
        self.assertEqual(1, len(found), test)
        self.assertNotIn("@QuarkusTest", found[0].read_text())

    def test_a_refused_runner_hands_over_to_a_second_one_and_only_that_one_fails_the_run(self):
        fill, refill = jobs(FILL)["fill"], jobs(FILL)["refill"]
        self.assertIn("continue-on-error: ${{ github.job == 'fill' }}\n", self.fetch())
        self.assertIn("filled: ${{ steps.maven-cache.outputs.cache-hit == 'true' "
                      "|| steps.fetch.outcome == 'success' }}\n", fill)
        self.assertIn("    needs: fill\n    if: needs.fill.outputs.filled != 'true'\n", refill)
        self.assertIn("    steps: &fill\n", fill)
        self.assertIn("    steps: *fill\n", refill)

    def test_no_event_runs_a_pull_requests_code_under_a_branchs_ref(self):
        # Under these a run saves to its own ref: a branch, a tag, or refs/pull/N/merge, which only that request reads.
        # pull_request_target, issue_comment and workflow_run would save to the default or base branch's.
        allowed = {"push", "pull_request", "merge_group", "schedule", "workflow_dispatch", "workflow_call"}
        callers = {FILL}
        while True:
            more = {name for name in workflows()
                    if any(f"uses: ./.github/workflows/{caller}" in text(name) for caller in callers)} | callers
            if more == callers:
                break
            callers = more
        self.assertLessEqual({"ci.yml", "nightly-checks.yml", "fork-dev-next-ci.yml", "fork-dev-image.yml"}, callers)
        for name in sorted(callers):
            with self.subTest(workflow=name):
                on = re.search(r"^on:\n((?:(?: .*)?\n)+)", text(name), re.MULTILINE).group(1)
                self.assertLessEqual(set(re.findall(r"^  ([\w-]+):", on, re.MULTILINE)), allowed)

    def test_checkstyle_retries_a_refused_download(self):
        for name in ("checkstyle.yml", "fork-dev-next-ci.yml"):
            with self.subTest(workflow=name):
                self.assertIn("run: python3 .github/ci/maven_compile.py -B checkstyle:check\n", text(name))


if __name__ == "__main__":
    unittest.main()
