"""Exercise the version resolver embedded in the image workflow."""

from pathlib import Path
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


if __name__ == "__main__":
    unittest.main()
