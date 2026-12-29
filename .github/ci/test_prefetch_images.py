"""Run the prefetch script with an owned fake Docker command; never contact a daemon."""
import os
import re
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = Path(os.environ.get("PREFETCH_SCRIPT_UNDER_TEST", ROOT / ".github/ci/prefetch-images.sh"))
FIXTURE = "RdsTemplateDatabaseRestoreDockerNightlyIntegrationTest"
IMAGE_ENTRY = re.compile(r'("floci\.services\.rds\.default-postgres-image"\s*,\s*")([^"]+)(")')


def configured_image(text):
    matches = IMAGE_ENTRY.findall(text)
    if len(matches) != 1:
        raise AssertionError("Expected exactly one PostgreSQL image setting")
    return matches[0][1]


def run_shard(root: Path, class_name: str) -> tuple[list[str], str]:
    (root / "src/main/resources/docker").mkdir(parents=True, exist_ok=True)
    (root / "src/main/java").mkdir(parents=True, exist_ok=True)
    for name in ("application.yml", "docker/ec2-volume-helper.Dockerfile"):
        shutil.copyfile(ROOT / "src/main/resources" / name, root / "src/main/resources" / name)
    (root / ".github/ci").mkdir(parents=True)
    shutil.copyfile(ROOT / ".github/ci/service-image.sh", root / ".github/ci/service-image.sh")
    binary = root / "bin"
    binary.mkdir()
    docker = binary / "docker"
    docker.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "$PREFETCH_DOCKER_CALLS"\n')
    docker.chmod(0o755)
    shard = root / "shard.txt"
    shard.write_text(class_name + "\n")
    calls = root / "docker-calls"
    calls.touch()
    log = root / "prefetch.log"
    env = {**os.environ, "PATH": str(binary) + os.pathsep + os.environ["PATH"],
           "PREFETCH_DOCKER_CALLS": str(calls), "PREFETCH_LOG": str(log)}
    result = subprocess.run(["bash", str(SCRIPT), str(shard)], cwd=root, env=env,
                            capture_output=True, text=True, timeout=30)
    if result.returncode:
        raise AssertionError(result.stderr)
    return calls.read_text().splitlines(), log.read_text()


class PostgisPrefetchTest(unittest.TestCase):
    def run_prefetch(self, selected=True, profile_image=None, missing_profile=False, inline_image=None, alternate_profile=False):
        with tempfile.TemporaryDirectory(prefix="postgis-prefetch-test-") as directory:
            root = Path(directory)
            test_sources = root / "src/test/java/renamed"
            test_sources.mkdir(parents=True)
            fixture = next((ROOT / "src/test/java").rglob(FIXTURE + ".java"))
            shutil.copyfile(fixture, test_sources / fixture.name)
            profile = next((ROOT / "src/test/java").rglob("CloudFormationSettingsProfile.java"))
            text = profile.read_text()
            if profile_image is not None:
                configured_image(text)
                text, replacements = IMAGE_ENTRY.subn(lambda match: match[1] + profile_image + match[3], text)
                self.assertEqual(1, replacements)
            if not missing_profile:
                (test_sources / profile.name).write_text(text)
            if alternate_profile:
                alternate_name = "SelectedRestoreProfile"
                fixture_copy = test_sources / fixture.name
                fixture_text, replacements = re.subn(
                    r"@TestProfile\([A-Za-z0-9_]+\.class\)",
                    "@TestProfile(" + alternate_name + ".class)", fixture_copy.read_text())
                self.assertEqual(1, replacements)
                fixture_copy.write_text(fixture_text)
                (test_sources / profile.name).write_text(profile.read_text())
                (test_sources / (alternate_name + ".java")).write_text(
                    text.replace(profile.stem, alternate_name))
            if inline_image is not None:
                with (test_sources / fixture.name).open("a") as out:
                    out.write('\nMap.entry("floci.services.rds.default-postgres-image", "' + inline_image + '");\n')
            return run_shard(root, FIXTURE if selected else "UnrelatedUnitTest")

    def test_current_named_profile_image_is_prefetched(self):
        calls, _ = self.run_prefetch()
        profile = next((ROOT / "src/test/java").rglob("CloudFormationSettingsProfile.java"))
        self.assertIn("pull -q " + configured_image(profile.read_text()), calls)

    def test_profile_override_is_read_instead_of_copying_an_image_pin(self):
        calls, _ = self.run_prefetch(profile_image="example.invalid/owned-postgis:test")
        self.assertIn("pull -q example.invalid/owned-postgis:test", calls)
        self.assertFalse(any("postgis/postgis:" in call for call in calls))

    def test_annotation_selects_alternate_profile_while_original_remains_available(self):
        image = "example.invalid/selected-postgis:test"
        calls, _ = self.run_prefetch(profile_image=image, alternate_profile=True)
        profile = next((ROOT / "src/test/java").rglob("CloudFormationSettingsProfile.java"))
        self.assertIn("pull -q " + image, calls)
        self.assertNotIn("pull -q " + configured_image(profile.read_text()), calls)

    def test_unselected_fixture_does_not_pull_its_image(self):
        calls, _ = self.run_prefetch(selected=False)
        self.assertFalse(any("postgis" in call for call in calls))

    def test_unreadable_profile_keeps_best_effort_skip_diagnostic(self):
        calls, log = self.run_prefetch(missing_profile=True)
        self.assertFalse(any("postgis" in call for call in calls))
        self.assertIn(FIXTURE + " default-postgres-image not readable", log)

    def test_inline_fixture_override_retains_precedence(self):
        calls, _ = self.run_prefetch(inline_image="example.invalid/inline-postgis:test")
        self.assertIn("pull -q example.invalid/inline-postgis:test", calls)
        self.assertFalse(any("postgis/postgis:" in call for call in calls))


def engine_default(engine: str) -> str:
    """The image EmulatorConfig names for an RDS engine, read without the script under test."""
    text = (ROOT / "src/main/java/io/floci/aws/config/EmulatorConfig.java").read_text()
    matches = re.findall(r'DEFAULT_' + engine + r'_IMAGE\s*=\s*"([^"]+)"', text)
    if len(matches) != 1:
        raise AssertionError("Expected exactly one " + engine + " default image")
    return matches[0]


class MysqlSnapshotPrefetchTest(unittest.TestCase):
    fixture = "RdsMysqlSnapshotDockerNightlyIntegrationTest"

    def snapshot_shard(self, rows: str, *, selected: bool = True) -> tuple[list[str], str]:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sources = root / "src/test/java/rds"
            sources.mkdir(parents=True)
            (sources / (self.fixture + ".java")).write_text(rows)
            config = Path("src/main/java/io/floci/aws/config/EmulatorConfig.java")
            (root / config.parent).mkdir(parents=True)
            shutil.copyfile(ROOT / config, root / config)
            return run_shard(root, self.fixture if selected else "UnrelatedUnitTest")

    def test_only_the_snapshot_shard_pulls_its_requested_engine_versions(self):
        rows = '    "mysql | 8.4 | SQL",\n    "mariadb | 11.4 | SQL"})\n'
        for selected in (True, False):
            with self.subTest(selected=selected):
                calls, log = self.snapshot_shard(rows, selected=selected)
                engines = [call for call in calls if call.startswith(("pull -q mysql:", "pull -q mariadb:"))]
                expected = ["pull -q mysql:8.4", "pull -q mariadb:11.4"] if selected else []
                self.assertCountEqual(expected, engines)
                self.assertNotIn("prefetch skipped: " + self.fixture, log)

    def test_unreadable_engine_row_warns_and_keeps_the_other_engine(self):
        rows = '    "mysql | 8.4 | SQL",\n    "mariadb, 11.4, SQL"})\n'
        calls, log = self.snapshot_shard(rows)
        self.assertIn("pull -q mysql:8.4", calls)
        self.assertFalse(any(call.startswith("pull -q mariadb:") for call in calls))
        self.assertIn("prefetch skipped: " + self.fixture + " mariadb", log)
        self.assertNotIn("prefetch skipped: " + self.fixture + " mysql", log)

    def test_the_default_version_is_pulled_by_the_reference_floci_starts(self):
        rows = '    "mysql | 8.0 | SQL",\n    "mariadb | 11 | SQL"})\n'
        calls, _ = self.snapshot_shard(rows)
        engines = [call for call in calls if call.startswith(("pull -q mysql:", "pull -q mariadb:"))]
        defaults = [engine_default("MYSQL"), engine_default("MARIADB")]
        for default in defaults:
            self.assertIn("@sha256:", default)
        self.assertCountEqual(["pull -q " + default for default in defaults], engines)

    def test_current_fixture_supplies_both_engines(self):
        fixture = next((ROOT / "src/test/java").rglob(self.fixture + ".java"))
        calls, log = self.snapshot_shard(fixture.read_text())
        for engine in ("mysql", "mariadb"):
            self.assertTrue(any(call.startswith("pull -q " + engine + ":") for call in calls), engine)
        self.assertNotIn("prefetch skipped: " + self.fixture, log)


def yaml_setting(key: str) -> str:
    """The one value application.yml holds for a setting, read without the script under test."""
    text = (ROOT / "src/main/resources/application.yml").read_text()
    matches = re.findall(r'^\s+' + re.escape(key) + r': *"?([^"\s#]+)"?\s*$', text, re.MULTILINE)
    if len(matches) != 1:
        raise AssertionError("Expected exactly one " + key + " setting, found " + str(len(matches)))
    return matches[0]


def service_setting(service: str, key: str) -> str:
    """The value application.yml holds for one service's key, read without the script under test."""
    inside = False
    for line in (ROOT / "src/main/resources/application.yml").read_text().splitlines():
        if line == "    " + service + ":":
            inside = True
        elif inside and re.match(r"^    [a-z]", line):
            break
        elif inside:
            match = re.match(r'^\s+' + re.escape(key) + r': *"?([^"\s#]+)"?\s*(#.*)?$', line)
            if match:
                return match.group(1)
    raise AssertionError("No " + service + "." + key + " setting")


class DigestPinnedImagePrefetchTest(unittest.TestCase):
    """An image Floci starts by name:tag@sha256 is pulled by that reference, so a run needs no second download."""
    # (a shard entry that selects the service, the service, the key of an image its tests start)
    service_images = (
        ("src/test/java/io/floci/aws/services/elasticache/ElastiCacheServiceTest.java", "elasticache", "default-image"),
        ("src/test/java/io/floci/aws/services/elasticache/ElastiCacheServiceTest.java", "elasticache",
         "default-memcached-image"),
        ("src/test/java/io/floci/aws/services/memorydb/MemoryDbServiceTest.java", "memorydb", "default-image"),
        ("RdsAwsDockerNightlyIntegrationTest", "rds", "default-sql-server-image"),
        ("src/test/java/io/floci/aws/services/redshift/RedshiftServiceTest.java", "redshift", "image-version"),
        ("DsqlDataPlaneIntegrationTest", "dsql", "image"),
        ("MwaaEnvironmentRestartDockerNightlyIntegrationTest", "mwaa", "default-postgres-image"),
        ("src/test/java/io/floci/aws/services/neptune/NeptuneServiceTest.java", "neptune", "default-image"),
        ("src/test/java/io/floci/aws/services/neptune/NeptuneServiceTest.java", "neptune", "default-neo4j-image"),
        ("src/test/java/io/floci/aws/services/docdb/DocDbServiceTest.java", "docdb", "default-image"),
        ("src/test/java/io/floci/aws/services/timestreaminfluxdb/TimestreamInfluxDbServiceTest.java",
         "timestream-influxdb", "default-image"),
        ("S3SelectDuckDockerNightlyIntegrationTest", "duck", "default-image"),
        ("GlueRedshiftEtlDockerNightlyIntegrationTest", "glue", "image"),
        ("src/test/java/io/floci/aws/services/verifiedpermissions/CedarSidecarManagerTest.java",
         "verifiedpermissions", "cedar-image"),
        ("src/test/java/io/floci/aws/services/appsync/GraphqlSidecarManagerTest.java", "appsync", "graphql-image"),
        ("AppSyncJsResolverDockerNightlyIntegrationTest", "appsync", "image"),
        ("src/test/java/io/floci/aws/services/eks/EksClusterManagerTest.java", "eks", "default-image"),
        ("CloudFormationUnchangedTaggedSettingsIamIntegrationTest", "aps", "cortex-image"),
        ("CloudFormationHalfMadeUpdateRollbackFirstTest", "aps", "cortex-image"),
    )
    ecr_shard = "src/test/java/io/floci/aws/services/ecr/EcrServiceTest.java"
    helper_checks = (
        "Ec2GuestShutdownDockerNightlyIntegrationTest", "EksNodeRestartDockerNightlyIntegrationTest",
        "EksAutoModeBlockStorageDockerNightlyIntegrationTest", "Ec2VolumeBlockDeviceDockerNightlyIntegrationTest",
        "Ec2RetainedVolumeDockerIntegrationTest")
    debian_guest_checks = (
        "Ec2VolumeBlockDeviceDockerNightlyIntegrationTest", "Ec2RetainedVolumeDockerIntegrationTest",
        "AutoScalingExitedGuestDockerIntegrationTest", "AutoScalingForceDeleteDockerIntegrationTest",
        "SsmExecutableScriptDockerIntegrationTest")

    def shard(self, class_name, *, with_test_images=False):
        with tempfile.TemporaryDirectory(prefix="digest-prefetch-test-") as directory:
            root = Path(directory)
            if with_test_images:
                testing = root / "src/test/java/io/floci/aws/testing"
                testing.mkdir(parents=True)
                source = next(path for path in (ROOT / "src/test/java").rglob("TestImages.java")
                              if path.parent.name == "testing")
                shutil.copyfile(source, testing / "TestImages.java")
            return run_shard(root, class_name)

    def pulled(self, calls):
        return [call.removeprefix("pull -q ") for call in calls if call.startswith("pull -q ")]

    def test_registry_default_is_a_tag_with_a_digest(self):
        self.assertRegex(yaml_setting("registry-image"), r"^registry:2@sha256:[0-9a-f]{64}$")

    def test_ecr_shard_pulls_the_registry_reference_floci_starts(self):
        calls, log = self.shard(self.ecr_shard)
        pulled = self.pulled(calls)
        self.assertIn(yaml_setting("registry-image"), pulled)
        self.assertNotIn("registry:2", pulled)
        self.assertNotIn("prefetch skipped: ecr.registry-image", log)

    def test_registry_nightly_check_pulls_the_registry_reference_floci_starts(self):
        calls, _ = self.shard("EcrRegistryAuthenticationDockerNightlyIntegrationTest")
        self.assertEqual([yaml_setting("registry-image")], [i for i in self.pulled(calls) if i.startswith("registry:")])

    def test_ecs_image_pull_check_uses_the_same_registry_reference(self):
        calls, _ = self.shard("EcsImagePullDockerIntegrationTest", with_test_images=True)
        registries = [image for image in self.pulled(calls) if image.startswith("registry:")]
        self.assertEqual([yaml_setting("registry-image")], registries)

    def test_volume_helper_checks_pull_the_base_the_helper_is_built_from(self):
        dockerfile = (ROOT / "src/main/resources/docker/ec2-volume-helper.Dockerfile").read_text()
        base = dockerfile.splitlines()[0].removeprefix("FROM docker.io/library/")
        for class_name in self.helper_checks:
            with self.subTest(class_name):
                calls, _ = self.shard(class_name)
                self.assertIn(base, self.pulled(calls))
                self.assertFalse([image for image in self.pulled(calls) if "volume-helper" in image])

    def test_debian_guest_checks_pull_the_pinned_image_the_tests_name(self):
        images = next(path for path in (ROOT / "src/test/java").rglob("TestImages.java")
                      if path.parent.name == "testing").read_text()
        debian = re.search(r'String DEBIAN = "([^"]+)"', images)[1]
        self.assertIn("@sha256:", debian)
        for class_name in self.debian_guest_checks:
            with self.subTest(class_name):
                calls, _ = self.shard(class_name, with_test_images=True)
                self.assertIn(debian, self.pulled(calls))

    def test_published_connection_check_pulls_the_socat_reference_floci_starts(self):
        calls, log = self.shard("Ec2PublishedConnectionNightlyIntegrationTest")
        socat = [image for image in self.pulled(calls) if image.startswith("alpine/socat:")]
        self.assertEqual([yaml_setting("socat-image")], socat)
        self.assertIn("@sha256:", socat[0])
        self.assertNotIn("prefetch skipped: ec2.socat-image", log)

    def test_service_shards_pull_the_pinned_reference_floci_starts(self):
        for shard, service, key in self.service_images:
            with self.subTest(service + "." + key):
                image = service_setting(service, key)
                self.assertIn("@sha256:", image)
                calls, log = self.shard(shard)
                self.assertIn(image, self.pulled(calls))
                self.assertNotIn("prefetch skipped: " + service + "." + key, log)

    def shard_with_source(self, class_name, source):
        """The shard run in a root that also holds one main source file the script reads."""
        with tempfile.TemporaryDirectory(prefix="digest-prefetch-test-") as directory:
            root = Path(directory)
            (root / source).parent.mkdir(parents=True)
            shutil.copyfile(ROOT / source, root / source)
            return run_shard(root, class_name)

    def catalog_image(self, source, default_pattern):
        text = (ROOT / source).read_text()
        default = re.search(default_pattern, text).group(1)
        return re.search(r'put\("' + re.escape(default) + r'", "([^"]+)"', text).group(1)

    def test_opensearch_checks_pull_the_default_engine_image_with_its_digest(self):
        source = "src/main/java/io/floci/aws/services/opensearch/OpenSearchVersions.java"
        image = self.catalog_image(source, r'DEFAULT_VERSION = "([^"]+)"')
        self.assertRegex(image, r"@sha256:[0-9a-f]{64}$")
        calls, log = self.shard_with_source("OpenSearchDomainRestartNightlyIntegrationTest", source)
        self.assertIn(image, self.pulled(calls))
        self.assertNotIn("prefetch skipped: OpenSearch default image", log)

    def test_flink_restart_check_pulls_the_runtime_image_with_its_digest(self):
        source = "src/main/java/io/floci/aws/services/kinesisanalytics/KinesisAnalyticsRuntimes.java"
        image = self.catalog_image(source, r'(FLINK-1_20)')
        self.assertRegex(image, r"^apache/flink:1\.20@sha256:[0-9a-f]{64}$")
        calls, _ = self.shard_with_source("KinesisAnalyticsFlinkRestartNightlyIntegrationTest", source)
        self.assertIn(image, self.pulled(calls))

    def test_lambda_checks_pull_the_runtime_image_with_its_digest(self):
        source = "src/main/java/io/floci/aws/services/lambda/launcher/ImageResolver.java"
        text = (ROOT / source).read_text()
        image = re.search(r'"(python:3\.12@sha256:[0-9a-f]{64})"', text).group(1)
        calls, _ = self.shard_with_source("SwfLambdaIntegrationTest", source)
        self.assertEqual(["public.ecr.aws/lambda/" + image],
                         [i for i in self.pulled(calls) if i.startswith("public.ecr.aws/lambda/")])

    def test_ec2_checks_pull_the_alpine_image_with_the_digest_the_catalog_pins(self):
        source = "src/main/resources/ec2/image-catalog.yaml"
        text = (ROOT / source).read_text()
        image = re.search(r"dockerImage: (public\.ecr\.aws/docker/library/alpine:latest@sha256:[0-9a-f]{64})",
                          text).group(1)
        for check in ("Ec2PublishedConnectionNightlyIntegrationTest",
                      "Ec2GuestShutdownDockerNightlyIntegrationTest",
                      "Ec2SshdRestartDockerNightlyIntegrationTest"):
            calls, _ = self.shard_with_source(check, source)
            self.assertIn(image, self.pulled(calls), check)

    def test_unrelated_shard_pulls_neither_pinned_image(self):
        calls, _ = self.shard("UnrelatedUnitTest")
        self.assertEqual([], self.pulled(calls))

    def test_compatibility_pre_pull_reads_the_registry_from_application_yml(self):
        text = (ROOT / ".github/workflows/compatibility.yml").read_text()
        self.assertIn('service-image.sh ecr registry-image', text)
        self.assertNotRegex(text, r"\bregistry:2\b")

    def test_compatibility_pre_pull_reads_the_database_defaults_floci_starts(self):
        text = (ROOT / ".github/workflows/compatibility.yml").read_text()
        for name in ("MYSQL", "POSTGRES"):
            self.assertIn('rds_default ' + name, text)
        self.assertIn('service-image.sh redshift image-version', text)
        self.assertNotRegex(text, r"\bmysql:8\.0\b|\bpostgres:1[56]-alpine\b")

    def test_compatibility_pre_pull_reads_the_influxdb_and_duck_images_from_application_yml(self):
        text = (ROOT / ".github/workflows/compatibility.yml").read_text()
        self.assertIn('service-image.sh timestream-influxdb default-image', text)
        self.assertIn('service-image.sh duck default-image', text)
        self.assertIn('service-image.sh verifiedpermissions cedar-image', text)
        self.assertIn('service-image.sh appsync graphql-image', text)
        self.assertNotRegex(text, r"\binfluxdb:2\.7\b|floci-duck:1\.2\.0|floci-sidecar-(cedar|graphql):")


if __name__ == "__main__":
    unittest.main()
