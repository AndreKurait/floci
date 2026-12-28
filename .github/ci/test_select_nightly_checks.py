"""Run with python3 -m unittest discover -s .github/ci -p 'test_select_nightly_checks.py'."""
from pathlib import Path
import json
import os
import re
import subprocess
import tempfile
import unittest
import unittest.mock

PATH = Path(__file__).with_name('select-nightly-checks.sh').resolve()
MAIN = 'src/main/java/io/floci/aws'
TEST = 'src/test/java/io/floci/aws'

# Class path -> source. Imports and names decide what a change selects, so each fixture carries only those.
SOURCES = {
    'services/rds/RdsMysqlDockerNightlyIntegrationTest': '',
    'services/cur/CurEmissionDockerNightlyIntegrationTest':
        'import io.floci.aws.services.floci.duck.FlociDuckClient;\nimport io.floci.aws.testing.TestImages;\n',
    'services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest':
        'import io.floci.aws.services.floci.duck.FlociDuckClient;\n',
    'services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest': '',
    'services/redshift/RedshiftCopyJobDockerNightlyIntegrationTest': '',
    'services/firehose/FirehoseRedshiftDeliveryDockerNightlyIntegrationTest':
        'import io.floci.aws.services.redshift.RedshiftService;\n',
    'services/redshiftserverless/RedshiftServerlessRuntimeDockerNightlyIntegrationTest': '',
    'services/stepfunctions/StepFunctionsRedshiftDataDockerNightlyIntegrationTest': '',
    'services/redshift/RedshiftS3AutoCopyDockerNightlyIntegrationTest': '',
    'services/cur/CurDailyEmissionAccountIsolationDockerNightlyIntegrationTest': '',
    'services/cur/CurNonDefaultAccountEmissionDockerNightlyIntegrationTest': '',
    'services/cur/ParquetEmitterDockerNightlyIntegrationTest': 'import io.floci.aws.services.s3.S3Service;\n',
    'services/emrserverless/EmrServerlessHiveDockerNightlyIntegrationTest': '',
    'services/appconfig/AppConfigAgentDockerNightlyIntegrationTest': '',
    'services/emr/EmrDockerRunnerNightlyIntegrationTest': '',
    'services/emr/EmrHueNightlyIntegrationTest': '',
    'services/emr/EmrJupyterHubNightlyIntegrationTest': '',
    'services/emr/EmrOozieNightlyIntegrationTest': '',
    'services/emr/EmrZeppelinNightlyIntegrationTest': '',
    'services/eks/EksEcrMirrorNightlyIntegrationTest': '',
    'services/eks/EksStackDockerNightlyIntegrationTest': '',
}
E2E = sorted('io/floci/aws/' + name for name in SOURCES if name.endswith('DockerNightlyIntegrationTest'))


class SelectNightlyChecksTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        for name, body in SOURCES.items():
            path = self.root / TEST / (name + '.java')
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body + 'class Fixture {}\n')

    def matrix(self, files=None):
        """The matrix the script writes, for a pull request changing files, or for a scheduled run when None."""
        output = self.root / 'output.txt'
        output.write_text('')
        env = dict(os.environ, GITHUB_OUTPUT=str(output))
        env.pop('PR', None)
        if files is not None:
            fixture = self.root / 'files.json'
            fixture.write_text(json.dumps([{'filename': f, 'patch': p} for f, p in files.items()]))
            env.update(PR='1', SELECT_NIGHTLY_FILES=str(fixture))
        result = subprocess.run(['bash', str(PATH)], cwd=self.root, capture_output=True, text=True, env=env)
        self.assertEqual(0, result.returncode, result.stderr)
        return json.loads(output.read_text().strip().removeprefix('matrix='))

    def select(self, files=None):
        """The selected classes per group, the docker-e2e jobs together, for a pull request or (None) a schedule."""
        groups = {}
        for entry in self.matrix(files):
            group = 'docker-e2e' if re.fullmatch(r'docker-e2e-\d+', entry['group']) else entry['group']
            groups.setdefault(group, []).extend(entry['classes'].split())
        return {group: sorted(classes) for group, classes in groups.items()}

    def e2e(self, files):
        return self.select(files).get('docker-e2e', [])

    def e2e_jobs(self, files=None):
        """The docker-e2e jobs in matrix order: [(group, timeout, classes)]."""
        return [(entry['group'], entry['timeout'], entry['classes'].split()) for entry in self.matrix(files)
                if entry['group'].startswith('docker-e2e')]

    def add_checks(self, count):
        """Adds count docker-e2e checks: every third on the default profile, the rest on one of ten shared profiles,
        and the last four each on a profile of their own. Returns the profile of every added class path."""
        profiles = {}
        for number in range(count):
            profile = None if number % 3 == 0 else 'Shared%d' % (number % 10)
            if number >= count - 4:
                profile = 'Own%d' % number
            name = 'io/floci/aws/services/bulk/Bulk%03dDockerNightlyIntegrationTest' % number
            path = self.root / 'src/test/java' / (name + '.java')
            path.parent.mkdir(parents=True, exist_ok=True)
            annotation = '' if profile is None else '@TestProfile(%s.class)\n' % profile
            path.write_text(annotation + 'class Fixture {}\n')
            profiles[name] = profile
        return profiles

    def test_dnsChangesStartThePullRequestWorkflow(self):
        workflow = PATH.parent.parent / 'workflows' / 'nightly-checks.yml'
        pull_request = workflow.read_text().split('  pull_request:', 1)[1].split('\npermissions:', 1)[0]
        self.assertIn("      - 'src/main/java/io/floci/aws/core/common/dns/**'", pull_request)

    def test_scheduleRunsEveryCheck(self):
        groups = self.select()
        self.assertEqual(E2E, groups['docker-e2e'])
        self.assertEqual(['io/floci/aws/services/emr/EmrDockerRunnerNightlyIntegrationTest'], groups['docker-runner'])
        self.assertEqual(['io/floci/aws/services/emr/EmrHueNightlyIntegrationTest',
                          'io/floci/aws/services/emr/EmrJupyterHubNightlyIntegrationTest',
                          'io/floci/aws/services/emr/EmrOozieNightlyIntegrationTest',
                          'io/floci/aws/services/emr/EmrZeppelinNightlyIntegrationTest'], groups['emr-apps'])
        self.assertEqual(['io/floci/aws/services/eks/EksEcrMirrorNightlyIntegrationTest'], groups['standard'])

    def test_changingTheSelectorOrItsWorkflowRunsEveryCheck(self):
        for path in ('.github/workflows/nightly-checks.yml', '.github/ci/select-nightly-checks.sh',
                     '.github/ci/test_select_nightly_checks.py', '.github/ci/run-nightly-checks.sh',
                     '.github/ci/test_run_nightly_checks.py'):
            with self.subTest(path=path):
                self.assertEqual(4, len(self.select({path: '+x'})))

    def test_aServiceSelectsItsOwnChecks(self):
        self.assertEqual(['io/floci/aws/services/rds/RdsMysqlDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/rds/RdsService.java': '+x'}))

    def test_flociDuckSelectsTheChecksThatImportItAndItsConsumers(self):
        self.assertEqual(['io/floci/aws/services/cur/CurDailyEmissionAccountIsolationDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurNonDefaultAccountEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/floci/duck/FlociDuckManager.java': '+x'}))

    def test_redshiftSelectsTheServicesThatRunOnItsEngine(self):
        self.assertEqual(['io/floci/aws/services/firehose/FirehoseRedshiftDeliveryDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftCopyJobDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftS3AutoCopyDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshiftserverless/'
                          'RedshiftServerlessRuntimeDockerNightlyIntegrationTest',
                          'io/floci/aws/services/stepfunctions/StepFunctionsRedshiftDataDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/redshift/RedshiftService.java': '+x'}))

    def test_s3SelectsTheChecksThatImportItAndThoseThatReachItThroughItsApi(self):
        self.assertEqual(['io/floci/aws/services/cur/CurDailyEmissionAccountIsolationDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurNonDefaultAccountEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/ParquetEmitterDockerNightlyIntegrationTest',
                          'io/floci/aws/services/emrserverless/EmrServerlessHiveDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftS3AutoCopyDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/s3/S3Service.java': '+x'}))

    def test_aCloudFormationChangeSelectsTheEksStackCheck(self):
        self.assertEqual(['io/floci/aws/services/eks/EksStackDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/cloudformation/CloudFormationService.java': '+x'}))

    def test_anEksChangeSelectsTheEksStackCheck(self):
        self.assertEqual(['io/floci/aws/services/eks/EksStackDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/eks/EksService.java': '+x'}))

    def test_aLambdaLauncherChangeSelectsTheAppConfigAgentCheck(self):
        self.assertEqual(['io/floci/aws/services/appconfig/AppConfigAgentDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/lambda/launcher/ContainerLauncher.java': '+x'}))

    def test_anImagePinSelectsEveryContainerCheck(self):
        pins = (('src/main/resources/application.yml',
                 '@@ -1 +1 @@\n-      image: postgres:16\n+      image: postgres:17'),
                ('src/test/resources/application.yml', '+      default-image: mysql:8.4'),
                (MAIN + '/config/EmulatorConfig.java', '-        String DEFAULT_MYSQL_IMAGE = "mysql:8.0";'),
                # GitHub sends no patch for a large file, so its change might be a pin.
                ('src/main/resources/application.yml', None))
        for path, patch in pins:
            with self.subTest(path=path, patch=patch):
                self.assertEqual(E2E, self.e2e({path: patch}))

    def test_aConfigChangeWithoutAnImageSelectsNoContainerCheck(self):
        self.assertEqual({}, self.select({'src/main/resources/application.yml': '@@ -1 +1 @@\n+      enabled: true',
                                          MAIN + '/config/EmulatorConfig.java': '+    boolean enabled();'}))

    def test_aTestHelperSelectsTheChecksThatNameIt(self):
        self.assertEqual(['io/floci/aws/services/cur/CurEmissionDockerNightlyIntegrationTest'],
                         self.e2e({TEST + '/testing/TestImages.java': '+x'}))

    def test_aChangedNightlyCheckRunsInItsGroup(self):
        self.assertEqual({'standard': ['io/floci/aws/services/eks/EksEcrMirrorNightlyIntegrationTest']},
                         self.select({TEST + '/services/eks/EksEcrMirrorNightlyIntegrationTest.java': '+x'}))

    def test_theSelectionDoesNotDependOnTheCallersLocale(self):
        # The lists are sorted bytewise; comm would refuse or misjoin them under a locale that collates otherwise.
        with unittest.mock.patch.dict(os.environ, LC_ALL='en_US.UTF-8', LANG='en_US.UTF-8'):
            self.assertEqual(['io/floci/aws/services/rds/RdsMysqlDockerNightlyIntegrationTest',
                              'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest'],
                             self.e2e({MAIN + '/services/rds/RdsService.java': '+x'}))

    def test_aServiceWithoutContainerChecksSelectsNothing(self):
        self.assertEqual({}, self.select({MAIN + '/services/sqs/SqsService.java': '+x'}))

    def test_everyDockerE2eCheckRunsInExactlyOneOfFourJobs(self):
        added = self.add_checks(150)
        jobs = self.e2e_jobs()
        self.assertEqual(['docker-e2e-1', 'docker-e2e-2', 'docker-e2e-3', 'docker-e2e-4'], [job[0] for job in jobs])
        classes = [name for _, _, names in jobs for name in names]
        self.assertEqual(sorted(E2E + list(added)), sorted(classes))
        self.assertEqual(len(classes), len(set(classes)))
        for group, timeout, names in jobs:
            with self.subTest(group=group):
                self.assertTrue(names)
                self.assertEqual(jobs[0][1], timeout)

    def test_theDockerE2eSplitNeverUsesMoreThanFourJobs(self):
        self.add_checks(300)
        self.assertEqual(4, len(self.e2e_jobs()))

    def test_theSameSelectionIsSplitTheSameWay(self):
        self.add_checks(150)
        self.assertEqual(self.matrix(), self.matrix())
        pin = {'src/main/resources/application.yml': None}
        self.assertEqual(self.matrix(pin), self.matrix(pin))

    def test_aSmallSelectionStaysInOneJob(self):
        self.add_checks(150)
        jobs = self.e2e_jobs({MAIN + '/services/rds/RdsService.java': '+x'})
        self.assertEqual(['docker-e2e-1'], [job[0] for job in jobs])
        self.assertEqual(['io/floci/aws/services/rds/RdsMysqlDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest'],
                         sorted(jobs[0][2]))

    def test_aJobTakesFortyChecksBeforeASecondJobStarts(self):
        pin = {'src/main/resources/application.yml': None}
        self.add_checks(40 - len(E2E))
        self.assertEqual(['docker-e2e-1'], [job[0] for job in self.e2e_jobs(pin)])
        self.add_checks(41 - len(E2E))
        jobs = self.e2e_jobs(pin)
        self.assertEqual(['docker-e2e-1', 'docker-e2e-2'], [job[0] for job in jobs])
        self.assertTrue(all(job[2] for job in jobs))

    def test_aProfileIsSplitOverJobsOnlyAtACut(self):
        added = self.add_checks(150)
        jobs = self.e2e_jobs()
        job_of = {name: group for group, _, names in jobs for name in names}
        spread = {}
        for name, profile in added.items():
            if profile is not None:
                spread.setdefault(profile, set()).add(job_of[name])
        # Consecutive slices of checks sorted by profile cut at most one profile at each of their boundaries.
        self.assertLessEqual(sum(len(groups) - 1 for groups in spread.values()), len(jobs) - 1)

    def test_theOtherGroupsAreTheSameWhateverTheDockerE2eSplit(self):
        self.add_checks(150)
        matrix = self.matrix()
        self.assertEqual(['standard', 'docker-runner'], [entry['group'] for entry in matrix[:2]])
        self.assertEqual([{'group': 'standard', 'timeout': 359,
                           'classes': 'io/floci/aws/services/eks/EksEcrMirrorNightlyIntegrationTest'},
                          {'group': 'docker-runner', 'timeout': 359,
                           'classes': 'io/floci/aws/services/emr/EmrDockerRunnerNightlyIntegrationTest'}], matrix[:2])

    def test_theWorkflowRunsEveryDockerE2eJob(self):
        workflow = (PATH.parent.parent / 'workflows' / 'nightly-checks.yml').read_text()
        self.assertNotIn("matrix.group == 'docker-e2e'", workflow)
        self.assertIn("startsWith(matrix.group, 'docker-e2e') && contains(matrix.classes, 'DynamoDbLocal", workflow)
        packaged = checks_steps()['Package Floci']
        self.assertIn("contains(matrix.classes, 'Ec2ControlNetworkRestartDockerNightlyIntegrationTest')", packaged)
        self.assertIn('maven_compile.py package', packaged)
        # One artifact per job: a name without the group would collide across the docker-e2e jobs.
        self.assertIn('name: nightly-checks-${{ matrix.group }}', workflow)


WORKFLOWS = PATH.parent.parent / 'workflows'
RUN_SCRIPT = PATH.parent / 'run-nightly-checks.sh'
MAVEN_KEY = "maven-all-${{ runner.os }}-${{ hashFiles('pom.xml') }}"


def checks_steps():
    """The steps of the nightly workflow's checks job without their comments, in order. A step is named by its name,
    or, when it has none, by its action and path ('actions/cache/restore ~/.m2/repository')."""
    body = (WORKFLOWS / 'nightly-checks.yml').read_text().split('\n  checks:\n', 1)[1].split('\n    steps:\n', 1)[1]
    steps = {}
    for text in re.split(r'\n(?=      - )', '\n' + body)[1:]:
        text = '\n'.join(line for line in text.split('\n') if not line.lstrip().startswith('#'))
        name = re.search(r'^      - name: (.+)$', text, re.MULTILINE)
        if name:
            steps[name.group(1)] = text
        else:
            action = re.search(r'^      - uses: ([^@\s]+)', text, re.MULTILINE).group(1)
            path = re.search(r'^          path: (.+)$', text, re.MULTILINE)
            steps[action + (' ' + path.group(1) if path else '')] = text
    return steps


class NightlyWorkflowTest(unittest.TestCase):
    def test_theHangGuardEndsTheTestJvmBeforeTheJobsOwnTimeout(self):
        steps = checks_steps()
        self.assertEqual('Note when the job started', next(iter(steps)))
        self.assertIn('echo "JOB_STARTED=$(date +%s)" >> "$GITHUB_ENV"', steps['Note when the job started'])
        run = steps['Run the nightly checks']
        self.assertIn('JOB_TIMEOUT_MINUTES: ${{ matrix.timeout }}', run)
        self.assertTrue(run.rstrip().endswith('.github/ci/run-nightly-checks.sh'), run)
        script = RUN_SCRIPT.read_text()
        self.assertIn('budget=$(( JOB_TIMEOUT_MINUTES * 60 - ($(date +%s) - JOB_STARTED) - reserve ))', script)
        self.assertIn('reserve="${RESERVE_SECONDS:-600}"', script)
        self.assertIn('-Dsurefire.timeout="$budget"', script)
        # Only the test run is guarded: a slow Maven download must not end a compile with a thread dump.
        self.assertEqual(0, sum('surefire.timeout' in text for text in steps.values()))

    def test_theWorkflowSetsAClassLimitOnlyForTheDockerE2eGroups(self):
        run = checks_steps()['Run the nightly checks']
        self.assertIn("CLASS_TIMEOUT_MINUTES: ${{ startsWith(matrix.group, 'docker-e2e') && '20' || '0' }}", run)
        self.assertIn('-Dnightly.class.timeout.minutes="${CLASS_TIMEOUT_MINUTES:-0}"', RUN_SCRIPT.read_text())

    def test_aHungGroupStillUploadsWhatTheRunScriptKept(self):
        upload = checks_steps()["Upload the checks' results"]
        self.assertIn('if: always()', upload)
        for path in ('nightly-pass-*.txt', 'nightly-hung.txt', 'target/surefire-reports/'):
            self.assertIn('            ' + path + '\n', upload + '\n')

    def test_theTestRunGoesOfflineOnlyAfterAnExactCacheHit(self):
        steps = checks_steps()
        self.assertIn('id: maven-cache', steps['actions/cache/restore ~/.m2/repository'])
        run = steps['Run the nightly checks']
        self.assertIn("MAVEN_OFFLINE: ${{ steps.maven-cache.outputs.cache-hit == 'true' && '-o' || '' }}", run)
        self.assertIn('"$mvnw" surefire:test -B ${MAVEN_OFFLINE:-}', RUN_SCRIPT.read_text())
        # The steps before it fetch what the cache lacks, retrying on a Maven Central refusal: none is offline.
        for name in ('Compile', 'Build the Floci image'):
            self.assertIn('python3 .github/ci/maven_compile.py', steps[name])
            self.assertNotIn(' -o ', steps[name])

    def test_theGroupsRestoreTheCopyTheMavenCacheJobSavedAndCiPruneKeeps(self):
        steps = checks_steps()
        self.assertIn('key: ' + MAVEN_KEY, steps['actions/cache/restore ~/.m2/repository'])
        self.assertNotIn('cache/save', '\n'.join(steps))
        nightly = (WORKFLOWS / 'nightly-checks.yml').read_text()
        self.assertIn('    needs: [select, maven-cache]\n', nightly.split('\n  checks:\n', 1)[1].split('\n    steps:\n', 1)[0])
        # The prune job lists main's entries by this prefix and keeps the entry of the current pom.xml.
        ci = (WORKFLOWS / 'ci.yml').read_text()
        self.assertIn("KEEP: maven-all-Linux-${{ hashFiles('pom.xml') }}", ci)
        self.assertIn('--key maven-all-Linux-', ci)


ROOT = Path(__file__).resolve().parents[2]
TESTS = ROOT / 'src/test/java'
DNS = 'io/floci/aws/core/common/dns/'
NAMES = [kind + 'PrivateDnsGuestDockerNightlyIntegrationTest' for kind in
         ('Ec2', 'Ec2Protected', 'Ecs', 'EcsProtected', 'EcsShared')]
EXPECTED = {DNS + name for name in NAMES}


class DnsGuestNightlyTest(unittest.TestCase):
    def select(self, changed=None):
        with tempfile.TemporaryDirectory() as directory:
            env = dict(os.environ)
            for key in ('PR', 'SELECT_NIGHTLY_FILES', 'GITHUB_OUTPUT'):
                env.pop(key, None)
            if changed is not None:
                files = Path(directory) / 'files.json'
                files.write_text(json.dumps([{'filename': path, 'patch': '+changed'} for path in changed]))
                env.update(PR='1', SELECT_NIGHTLY_FILES=str(files))
            result = subprocess.run(['bash', '.github/ci/select-nightly-checks.sh'], cwd=ROOT,
                                    env=env, capture_output=True, text=True, check=True)
            return {name for group in json.loads(result.stdout) if group['group'].startswith('docker-e2e')
                    for name in group['classes'].split()}

    def test_schedule_discovers_all_five_guests(self):
        self.assertTrue(EXPECTED <= self.select())
        for name in NAMES:
            self.assertTrue((TESTS / DNS / (name + '.java')).is_file())

    def test_each_guest_change_selects_itself(self):
        for name in NAMES:
            with self.subTest(name=name):
                self.assertIn(DNS + name, self.select(['src/test/java/' + DNS + name + '.java']))

    def test_services_select_inherited_guests(self):
        for service in ('ec2', 'ecs', 'route53', 'cloudmap'):
            expected = {name for name in EXPECTED if service != 'ecs' or '/Ecs' in name}
            with self.subTest(service=service):
                selected = self.select(['src/main/java/io/floci/aws/services/' + service + '/Service.java'])
                self.assertEqual(expected, selected & EXPECTED)

    def test_base_guest_change_selects_inherited_guests(self):
        for kind in ('Ec2', 'Ecs'):
            with self.subTest(kind=kind):
                expected = {name for name in EXPECTED if '/' + kind in name}
                base = 'src/test/java/' + DNS + kind + 'PrivateDnsGuestDockerNightlyIntegrationTest.java'
                self.assertEqual(expected, self.select([base]) & EXPECTED)

    def test_dns_implementation_selects_all_guests(self):
        selected = self.select(['src/main/java/io/floci/aws/core/common/dns/EmbeddedDnsServer.java'])
        self.assertEqual(EXPECTED, selected & EXPECTED)

    def test_each_guest_prefetches_python_and_helper_base(self):
        images = (TESTS / 'io/floci/aws/testing/TestImages.java').read_text()
        python_image = images.split('PYTHON_ALPINE = "', 1)[1].split('"', 1)[0]
        for name in NAMES:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                temp = Path(directory)
                docker = temp / 'docker'
                docker.write_text('#!/bin/sh\nprintf "%s\\n" "$3" >> "$PULLS"\n')
                docker.chmod(0o755)
                shard = temp / 'shard.txt'
                shard.write_text(DNS + name + '\n')
                pulls = temp / 'pulls.txt'
                pulls.write_text('')
                log = temp / 'prefetch.log'
                env = dict(os.environ, PATH=str(temp) + ':' + os.environ['PATH'],
                           PULLS=str(pulls), PREFETCH_LOG=str(log))
                subprocess.run(['bash', '.github/ci/prefetch-images.sh', str(shard)], cwd=ROOT,
                               env=env, capture_output=True, text=True, check=True)
                self.assertEqual({python_image, 'alpine:3.21'}, set(pulls.read_text().splitlines()))
                self.assertNotIn('stale prefetch key', log.read_text())


class DockerE2eSplitRepositoryTest(unittest.TestCase):
    def test_every_docker_e2e_check_of_the_repository_runs_in_exactly_one_of_at_most_four_jobs(self):
        env = {key: value for key, value in os.environ.items()
               if key not in ('PR', 'SELECT_NIGHTLY_FILES', 'GITHUB_OUTPUT')}
        result = subprocess.run(['bash', '.github/ci/select-nightly-checks.sh'], cwd=ROOT,
                                env=env, capture_output=True, text=True, check=True)
        jobs = [group for group in json.loads(result.stdout) if group['group'].startswith('docker-e2e')]
        self.assertTrue(1 <= len(jobs) <= 4)
        self.assertEqual(['docker-e2e-%d' % number for number in range(1, len(jobs) + 1)],
                         [job['group'] for job in jobs])
        selected = sorted(name for job in jobs for name in job['classes'].split())
        on_disk = sorted(str(path.relative_to(TESTS))[:-len('.java')]
                         for path in TESTS.rglob('*DockerNightlyIntegrationTest.java'))
        self.assertEqual(on_disk, selected)


# Gates that read a property or variable nothing in CI sets, so the class is selected and skips wherever CI runs it.
# Each is deliberate and says why it is left out; a new one fails the inventory below until it is listed here.
OPT_IN_GATES = {
    'eks.worker.integration.namespace':
        'the private guest-worker harness supplies the cluster and these properties, and no hosted runner has it',
    'floci.test.isolated-helper-docker':
        'it replaces a shared base image tag, so it runs only against a disposable Docker daemon',
}
# What ci.yml's "Compute shard include list" step picks; pom.xml leaves the *NightlyIntegrationTest ones out of it.
SHARD_NAME = re.compile(r'(Test.*|.*Test|.*Tests|.*TestCase)')
TEST_METHOD = re.compile(r'^\s*@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b', re.MULTILINE)
DECLARATION = re.compile(r'^((?:(?:public|protected|private|abstract|final|sealed|non-sealed|static)\s+)*)'
                         r'(class|interface)\s+(\w+)', re.MULTILINE)
GATE = re.compile(r'@Enabled(?:IfSystemProperty|IfEnvironmentVariable)\(\s*named\s*=\s*("[^"]+"|[\w.]+)')


def sources_of_tests():
    """Every file under src/test/java: {class path: source}."""
    return {str(path.relative_to(TESTS))[:-len('.java')]: path.read_text(encoding='utf-8')
            for path in sorted(TESTS.rglob('*.java'))}


def gate_names(source):
    """The properties and variables a class's @EnabledIf... annotations read, a constant read from its own source."""
    names = []
    for token in GATE.findall(source):
        if token.startswith('"'):
            names.append(token.strip('"'))
            continue
        constant = re.search(r'\b%s\s*=\s*"([^"]+)"' % re.escape(token.rsplit('.', 1)[-1]), source)
        names.append(constant.group(1) if constant else token)
    return names


class TestInventoryRepositoryTest(unittest.TestCase):
    """Every test class of the repository is picked by a shard or by a nightly group, and none waits on a gate that
    nothing sets without saying so. The shards pick *Test, Test*, *Tests and *TestCase files, the nightly workflow every
    *NightlyIntegrationTest file."""

    def test_aTestMethodIsInAClassTheShardsOrTheNightlyChecksPick(self):
        sources = sources_of_tests()
        # {class path: abstract} for every class; withTests holds those that declare a test method.
        abstract = {}
        withTests = set()
        for path, source in sources.items():
            declaration = DECLARATION.search(source)
            if declaration:
                abstract[path] = 'abstract' in declaration.group(1).split() or declaration.group(2) == 'interface'
                if TEST_METHOD.search(source):
                    withTests.add(path)
        simple = {path: path.rsplit('/', 1)[-1] for path in abstract}
        runs = {simple[path] for path in abstract if not abstract[path] and SHARD_NAME.fullmatch(simple[path])}
        left_out = sorted(path for path in withTests if not abstract[path] and not SHARD_NAME.fullmatch(simple[path]))
        self.assertEqual([], left_out, 'a test class no shard or nightly group picks: name it *Test or '
                                       '*NightlyIntegrationTest')
        # A base class with test methods runs through its subclasses, so one of them has to run.
        bases = {path for path in withTests if abstract[path]}
        found = True
        while found:
            found = False
            for path in sorted(bases):
                pattern = re.compile(r'\b(?:extends|implements)\s+%s\b' % re.escape(simple[path]))
                if any(pattern.search(source) and other.rsplit('/', 1)[-1] in runs
                       for other, source in sources.items() if other != path):
                    bases.discard(path)
                    runs.add(simple[path])
                    found = True
        self.assertEqual([], sorted(bases), 'a base class with test methods that no class running in a shard or '
                                            'nightly group extends')

    def test_theNightlyFlagIsReadOnlyByClassesNamedAsNightlyChecks(self):
        offenders = [path for path, source in sources_of_tests().items()
                     if 'nightly.checks.enabled' in source and not path.endswith('NightlyIntegrationTest')]
        self.assertEqual([], offenders, 'a class that skips without -Dnightly.checks.enabled=true but is not named '
                                        '*NightlyIntegrationTest: no shard runs it and no nightly group picks it')

    def test_everyNightlyCheckOfTheRepositoryRunsInExactlyOneGroupOfAScheduledRun(self):
        env = {key: value for key, value in os.environ.items()
               if key not in ('PR', 'SELECT_NIGHTLY_FILES', 'GITHUB_OUTPUT')}
        result = subprocess.run(['bash', '.github/ci/select-nightly-checks.sh'], cwd=ROOT,
                                env=env, capture_output=True, text=True, check=True)
        selected = sorted(name for group in json.loads(result.stdout) for name in group['classes'].split())
        on_disk = sorted(str(path.relative_to(TESTS))[:-len('.java')]
                         for path in TESTS.rglob('*NightlyIntegrationTest.java'))
        self.assertEqual(on_disk, selected)

    def test_aGateNothingInCiSetsIsListedWithItsReason(self):
        setters = ''.join(path.read_text(encoding='utf-8') for path in
                          [ROOT / 'Makefile', ROOT / 'pom.xml', *sorted((ROOT / '.github/workflows').glob('*.yml')),
                           *sorted((ROOT / '.github/ci').glob('*.sh'))])
        read = set()
        for source in sources_of_tests().values():
            read.update(gate_names(source))
        read.discard('nightly.checks.enabled')
        unset = {name for name in read if name not in setters}
        self.assertEqual(set(OPT_IN_GATES), unset,
                         'a gate that no workflow, script, Makefile target or pom.xml sets leaves its class skipped '
                         'in every run: set it where the class should run, or list it in OPT_IN_GATES with the '
                         'reason it is left out (and drop a listed gate that is now set or no longer read)')


if __name__ == '__main__':
    unittest.main()
