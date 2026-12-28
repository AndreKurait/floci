"""Exercise the version resolver embedded in the image workflow."""

from pathlib import Path
import os
import textwrap
import re
import subprocess
import tempfile
import unittest


WORKFLOW = Path(__file__).resolve().parents[1] / "workflows" / "build-images.yml"
ROOT = WORKFLOW.parents[2]


def resolver():
    workflow = WORKFLOW.read_text()
    match = re.search(
        r'product_version="\$\(python3 - <<\'PY\'\n(.*?)\n          PY\n          \)"',
        workflow,
        re.DOTALL,
    )
    if match is None:
        raise AssertionError("Image workflow must embed its source-ref-independent version resolver")
    return "\n".join(line.removeprefix("          ") for line in match.group(1).splitlines())


class ImageProjectVersionTest(unittest.TestCase):
    def resolve(self, body):
        with tempfile.TemporaryDirectory() as directory:
            Path(directory, "pom.xml").write_text(
                '<project xmlns="http://maven.apache.org/POM/4.0.0">'
                "<modelVersion>4.0.0</modelVersion>" + body + "</project>"
            )
            return subprocess.run(
                ["python3", "-c", resolver()],
                cwd=directory,
                capture_output=True,
                text=True,
                check=False,
            )

    def test_literal_project_versions_need_no_maven_or_other_checkout_files(self):
        for version in ("2.6.0", "2.6.1-SNAPSHOT", "2.7.0-rc.1", "2.7.0+build.12"):
            with self.subTest(version=version):
                result = self.resolve(f"<version>{version}</version>")
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(version + "\n", result.stdout)

    def test_parent_version_cannot_replace_the_project_version(self):
        result = self.resolve("<parent><version>9.0.0</version></parent><version>2.6.0</version>")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("2.6.0\n", result.stdout)

    def test_missing_or_unresolved_versions_fail_with_a_visible_diagnostic(self):
        for body in (
            "",
            "<version> </version>",
            "<parent><version>9.0.0</version></parent>",
            "<version>${revision}</version>",
            "<version>2.6.0\nunexpected-output</version>",
        ):
            with self.subTest(body=body):
                result = self.resolve(body)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("", result.stdout)
                self.assertIn("literal semantic project version", result.stderr)

    def test_current_repository_pom_resolves(self):
        result = subprocess.run(
            ["python3", "-c", resolver()], cwd=ROOT, capture_output=True, text=True, check=False
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertRegex(result.stdout, r"^[0-9]+\.[0-9]+\.[0-9]+[^\n]*\n$")


class UpstreamImageProjectVersionTest(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.project = Path(temporary.name)
        self.output = self.project / "output"
        subprocess.run(["git", "init", "-q"], cwd=self.project, check=True)
        subprocess.run(
            ["git", "-c", "user.name=Test", "-c", "user.email=test@example.com",
             "-c", "commit.gpgsign=false", "commit", "--allow-empty", "-qm", "test"],
            cwd=self.project, check=True,
        )
        self.workflow = WORKFLOW.read_text()
        self.read_version = self.step_script("Read literal project version")
        self.resolve_source = self.step_script("Resolve source revision")

    def step_script(self, name: str) -> str:
        after_name = self.workflow.split(f"      - name: {name}\n", 1)[1]
        step = after_name.partition("\n      - ")[0]
        lines = iter(step.splitlines())
        run_line = next((line for line in lines if line.startswith("        run: ")), "")
        self.assertTrue(run_line.endswith(" |"), f"Missing literal run block for {name}")
        script_lines = []
        for line in lines:
            if line and not line.startswith("          "):
                break
            script_lines.append(line)
        return textwrap.dedent("\n".join(script_lines))

    def run_step(self, script: str, output: Path, **variables: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["bash", "-eo", "pipefail", "-c", script], cwd=self.project,
            env=dict(os.environ, GITHUB_OUTPUT=str(output), **variables), capture_output=True, text=True, timeout=10,
        )

    def resolve(self, model: str) -> subprocess.CompletedProcess[str]:
        (self.project / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0">'
            "<modelVersion>4.0.0</modelVersion>" + model + "</project>"
        )
        self.output.write_text("")
        pom_output = self.project / "pom-output"
        pom_output.write_text("")
        result = self.run_step(self.read_version, pom_output)
        if result.returncode != 0:
            return result
        version = pom_output.read_text().removeprefix("version=").rstrip("\n")
        return self.run_step(self.resolve_source, self.output, POM_VERSION=version)

    def test_prepare_only_bootstraps_maven_for_the_fallback(self):
        prepare = self.workflow.split("  prepare:\n", 1)[1].split("  build-native-amd64:\n", 1)[0]
        bootstrap = prepare.split("      - name: Bootstrap Maven for version resolution\n", 1)[1]
        bootstrap = bootstrap.split("      - name:", 1)[0]
        self.assertIn("        if: steps.pom.outputs.version == ''\n", bootstrap)
        self.assertIn("./mvnw --version", bootstrap)
        self.assertIn("POM_VERSION: ${{ steps.pom.outputs.version }}", prepare)

    def test_bootstrap_retries_and_returns_the_final_wrapper_status(self):
        bootstrap = self.step_script("Bootstrap Maven for version resolution")
        wrapper = self.project / "mvnw"
        wrapper.write_text(textwrap.dedent("""\
            #!/bin/sh
            set -eu
            echo "$*" >> calls
            attempt=$(wc -l < calls)
            status=$(sed -n "${attempt}p" outcomes)
            exit "${status:?unexpected extra attempt}"
        """))
        wrapper.chmod(0o755)
        sleep = self.project / "sleep"
        sleep.write_text("#!/bin/sh\necho wait >> waits\n")
        sleep.chmod(0o755)
        calls = self.project / "calls"
        waits = self.project / "waits"

        for outcomes in ((0,), (7, 0), (7, 7, 0), (7, 7, 42), (7, 7, 124)):
            with self.subTest(outcomes=outcomes):
                calls.write_text("")
                waits.write_text("")
                (self.project / "outcomes").write_text("".join(f"{status}\n" for status in outcomes))
                result = self.run_step(bootstrap, self.output, PATH=f"{self.project}:{os.environ['PATH']}")
                self.assertEqual(outcomes[-1], result.returncode, result.stderr)
                self.assertEqual(["--version"] * len(outcomes), calls.read_text().splitlines())
                self.assertEqual(["wait"] * (len(outcomes) - 1), waits.read_text().splitlines())

    def test_bootstrap_retries_a_hung_wrapper_and_returns_the_timeout_status(self):
        bootstrap = self.step_script("Bootstrap Maven for version resolution")
        timeout_command = "timeout --kill-after=5s 60s"
        self.assertIn(timeout_command, bootstrap)
        # Shorten both timers. The shell function skips only the workflow's retry delay.
        bootstrap = "sleep() { :; }\n" + bootstrap.replace(timeout_command, "timeout --kill-after=0.5s 0.5s")
        wrapper = self.project / "mvnw"
        wrapper.write_text(textwrap.dedent("""\
            #!/bin/sh
            echo "$*" >> calls
            if [ "$IGNORE_TERM" = yes ]; then
                trap '' TERM
            fi
            exec sleep 5
        """))
        wrapper.chmod(0o755)
        calls = self.project / "calls"
        for ignore_term, expected_status in (("no", 124), ("yes", 137)):
            with self.subTest(ignore_term=ignore_term):
                calls.write_text("")
                result = self.run_step(bootstrap, self.output, IGNORE_TERM=ignore_term)
                self.assertEqual(expected_status, result.returncode, result.stderr)
                self.assertEqual(["--version"] * 3, calls.read_text().splitlines())

    def test_literal_project_version_needs_no_maven(self):
        parent = "<parent><version>9.0.0</version></parent>"
        for version in ("2.6.0", "2.6.1-SNAPSHOT", "2.7.0-rc.1", "2.7.0+build.12"):
            with self.subTest(version=version):
                result = self.resolve(parent + f"<version>{version}</version>")
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("product-version=" + version, self.output.read_text().splitlines())

    def test_maven_resolves_versions_the_xml_reader_cannot(self):
        wrapper = self.project / "mvnw"
        wrapper.write_text(
            '#!/bin/sh\n'
            '[ "$*" = "-q -DforceStdout help:evaluate -Dexpression=project.version" ] || exit 1\n'
            'echo 3.2.1\n'
        )
        wrapper.chmod(0o755)
        for model in (
            "<parent><version>3.2.1</version></parent>",
            "<version>${revision}</version>",
            "<version>3.2.1</version><description>one&nbsp;two</description>",
        ):
            with self.subTest(model=model):
                result = self.resolve(model)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("product-version=3.2.1", self.output.read_text().splitlines())

    def test_unresolved_maven_result_does_not_write_outputs(self):
        wrapper = self.project / "mvnw"
        wrapper.write_text("#!/bin/sh\necho '${revision}'\n")
        wrapper.chmod(0o755)
        result = self.resolve("<version>${revision}</version>")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Expected a single project version", result.stderr)
        self.assertEqual("", self.output.read_text())

    def test_multiline_project_version_does_not_write_outputs(self):
        result = self.resolve("<version>2.6.0\nother=value</version>")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Expected a single project version", result.stderr)
        self.assertEqual("", self.output.read_text())


if __name__ == "__main__":
    unittest.main()
