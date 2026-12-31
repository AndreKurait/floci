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
    'services/redshift/RedshiftSpectrumRoleChainDockerNightlyIntegrationTest': '',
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
CHECK = 'io/floci/aws/services/'
RDS = [CHECK + 'rds/RdsMysqlDockerNightlyIntegrationTest',
       CHECK + 'rds/export/RdsSnapshotExportDockerNightlyIntegrationTest']
YAML = 'src/main/resources/application.yml'
CONFIG = MAIN + '/config/EmulatorConfig.java'
DOCKER = MAIN + '/core/common/docker/'
SELECTOR = '.github/ci/select-nightly-checks.sh'
SCOPE = '.github/ci/nightly_change_scope.py'
RUN = '.github/ci/run-nightly-checks.sh'
WORKFLOW = '.github/workflows/nightly-checks.yml'

# The shared files at the base commit, which nightly_change_scope.py reads beside the change.
BASE_FILES = {
    YAML: '''floci:
  network:
    helper-image: floci/network-helper:local
  storage:
    services:
      rds:
        init-image: busybox:stable
  services:
    rds:
      enabled: true
      default-image: "postgres:16"  # the engine
    emr:
      hue:
        image: gethue/hue:4
    ui:
      image: floci/ui:1
    imagebuilder:
      enabled: true
''',
    CONFIG: '''public interface EmulatorConfig {
    ServicesConfig services();
    NetworkConfig network();
    interface NetworkConfig {
        @WithDefault("helper:1")
        String helperImage();
        SharedConfig shared();
    }
    interface ServicesConfig {
        RdsServiceConfig rds();
        EmrServiceConfig emr();
        CurServiceConfig cur();
    }
    interface RdsServiceConfig {
        String DEFAULT_MYSQL_IMAGE = "mysql:8.0";
        /** The image {@code "of"} the engine. */
        @WithDefault("postgres:16")
        String defaultImage();
        boolean enabled();
        SharedConfig shared();
    }
    interface EmrServiceConfig { Optional<HueConfig> hue(); }
    interface HueConfig { @WithDefault("hue:{4;}") String image(); }
    interface CurServiceConfig extends DuckConfig { boolean enabled(); }
    interface DuckConfig { String duckImage(); }
    interface SharedConfig { String sharedImage(); }
}
''',
    MAIN + '/services/rds/RdsService.java': 'class RdsService { ContainerFiles files; }',
    MAIN + '/services/emr/EmrService.java': 'class EmrService { /** Not a {@link ContainerFiles}. */ }',
    MAIN + '/services/cur/CurService.java': 'class CurService {}',
    MAIN + '/services/imagebuilder/ImageBuilderService.java': 'class ImageBuilderService {}',
    MAIN + '/services/redshift/RedshiftService.java':
        'class RedshiftService { String image = config.services().rds().defaultImage(); }',
    MAIN + '/lifecycle/Startup.java': 'class Startup { SharedTool tool; }',
    MAIN + '/core/common/dns/DnsServer.java': 'class DnsServer { BridgeAddress address; }',
    DOCKER + 'ContainerFiles.java': 'class ContainerFiles { TarReader reader; }',
    DOCKER + 'TarReader.java': 'class TarReader {}',
    DOCKER + 'SharedTool.java': 'class SharedTool {}',
    DOCKER + 'BridgeAddress.java': 'class BridgeAddress {}',
    DOCKER + 'Unnamed.java': 'class Unnamed {}',
    DOCKER + 'Listener.java': 'class Listener { void on(@Observes Event e) {} }',
    DOCKER + 'Plan.java': 'interface Plan {}',
    DOCKER + 'FastPlan.java': 'class FastPlan implements Plan {}',
    MAIN + '/services/cur/CurRunner.java': 'class CurRunner { Plan plan; Listener listener; }',
    WORKFLOW: 'jobs:\n  # a comment\n  - uses: actions/checkout@abc # v1\n  checks:\n    timeout: 1\n',
    SELECTOR: PATH.read_text(),
    SCOPE: PATH.with_name('nightly_change_scope.py').read_text(),
    RUN: '# a comment\nmvn test\n',
}
E2E = sorted('io/floci/aws/' + name for name in SOURCES if name.endswith('DockerNightlyIntegrationTest'))


def git(root, *args):
    subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'commit.gpgsign=false', *args],
                   cwd=root, check=True, capture_output=True, text=True)


def write(root, path, text):
    (root / path).parent.mkdir(parents=True, exist_ok=True)
    (root / path).write_text(text)


def repository(test_class, files):
    """The root of a repository with the files committed, removed with the test class."""
    directory = tempfile.TemporaryDirectory()
    test_class.addClassCleanup(directory.cleanup)
    root = Path(directory.name)
    for path, text in files.items():
        write(root, path, text)
    git(root, 'init', '-q')
    git(root, 'add', '-A')
    git(root, 'commit', '-qm', 'base')
    return root


def run_selector(root, changes=None):
    """The selection's matrix, for a commit that makes changes ({path: text, or None to delete}) or for a schedule."""
    env = {key: value for key, value in os.environ.items() if key not in ('BASE', 'GITHUB_OUTPUT')}
    if changes is not None:
        for path, text in changes.items():
            if text is None:
                (root / path).unlink()
            else:
                write(root, path, text)
        git(root, 'add', '-A')
        git(root, 'commit', '-qm', 'change')
        env['BASE'] = 'HEAD^1'
    try:
        result = subprocess.run(['bash', SELECTOR], cwd=root, capture_output=True, text=True, env=env)
    finally:
        if changes is not None:
            git(root, 'reset', '-q', '--hard', 'HEAD^1')
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return json.loads(result.stdout)


class SelectNightlyChecksTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tests = {f'{TEST}/{name}.java': body + 'class Fixture {}\n' for name, body in SOURCES.items()}
        cls.root = repository(cls, {**tests, **BASE_FILES})

    def select(self, files=None):
        """The selected classes per group, for a pull request changing files, or for a scheduled run when None."""
        groups = {}
        for entry in run_selector(self.root, files):
            groups.setdefault(entry['group'], []).extend(entry['classes'].split())
        return {group: sorted(classes) for group, classes in groups.items()}

    def e2e(self, files):
        return self.select(files).get('docker-e2e', [])

    def replaced(self, path, old, new):
        """The base's file with one text replaced, as a change to it."""
        self.assertEqual(1, BASE_FILES[path].count(old), old)
        return {path: BASE_FILES[path].replace(old, new)}

    def add_checks(self, count):
        """Commits count more docker-e2e checks for this test: every third on the default profile, the rest on one of
        ten shared profiles, and the last four each on a profile of their own. Returns each one's profile."""
        profiles = {}
        for number in range(count):
            profile = None if number % 3 == 0 else 'Shared%d' % (number % 10)
            if number >= count - 4:
                profile = 'Own%d' % number
            name = CHECK + 'bulk/Bulk%03dDockerNightlyIntegrationTest' % number
            annotation = '' if profile is None else '@TestProfile(%s.class)\n' % profile
            write(self.root, f'src/test/java/{name}.java', annotation + 'class Fixture {}\n')
            profiles[name] = profile
        git(self.root, 'add', '-A')
        git(self.root, 'commit', '-qm', 'checks')
        self.addCleanup(git, self.root, 'reset', '-q', '--hard', 'HEAD^1')
        return profiles

    def e2e_jobs(self, files=None):
        """The docker-e2e jobs in matrix order: [(name, timeout, classes)]."""
        return [(entry['name'], entry['timeout'], entry['classes'].split())
                for entry in run_selector(self.root, files) if entry['group'] == 'docker-e2e']

    def every_container(self):
        """A change that selects every docker-e2e check."""
        return self.replaced(YAML, 'network-helper:local', 'network-helper:1')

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

    def test_changingTheWorkflowRunsEveryCheck(self):
        self.assertEqual(self.select(), self.select(self.replaced(WORKFLOW, 'timeout: 1', 'timeout: 2')))

    def test_changingTheWorkflowsCommentsSelectsNothing(self):
        self.assertEqual({}, self.select(self.replaced(WORKFLOW, '# a comment', '# another')))
        self.assertEqual({}, self.select(self.replaced(WORKFLOW, '# v1', '# v1.0')))
        self.assertEqual(self.select(), self.select(self.replaced(WORKFLOW, '@abc', '@abd')))

    def test_changingTheRunScriptRunsEveryCheckAndItsCommentsNone(self):
        self.assertEqual(self.select(), self.select(self.replaced(RUN, 'mvn test', 'mvn verify')))
        self.assertEqual({}, self.select(self.replaced(RUN, '# a comment', '# another')))

    def test_changingTheSelectionRulesRunsEveryCheck(self):
        for change in (self.replaced(SELECTOR, "    'floci:/services/redshift/", "    'sqs:/services/redshift/"),
                       self.replaced(SELECTOR, 'SPLIT_OVER=40', 'SPLIT_OVER=50'),
                       self.replaced(SCOPE, "PER_SERVICE = ('ServicesConfig', ", "PER_SERVICE = ("
                                                                                 "'ServicesConfig', 'Other', ")):
            with self.subTest(change=list(change)):
                self.assertEqual(self.select(), self.select(change))

    def test_anImageSettingSelectsItsServicesChecksOfEveryGroup(self):
        for change in (self.replaced(YAML, 'gethue/hue:4', 'gethue/hue:5'),
                       self.replaced(CONFIG, 'hue:{4;}', 'hue:{5;}')):
            with self.subTest(change=list(change)):
                groups = self.select(change)
                self.assertEqual(['docker-runner', 'emr-apps'], sorted(groups))
                self.assertTrue(all('/services/emr/' in name for checks in groups.values() for name in checks))
        self.assertEqual({}, self.select({MAIN + '/services/emr/EmrService.java': 'class EmrService {}'}))

    def test_changingAGroupsTimeoutRunsThatGroup(self):
        self.assertEqual(['emr-apps'], list(self.select(self.replaced(SELECTOR, 'emr-apps:221', 'emr-apps:230'))))

    def test_movingACheckToAnotherGroupRunsTheGroupItJoins(self):
        groups = self.select(self.replaced(SELECTOR, "APPS='/(EmrZeppelin|", "APPS='/(EksEcrMirror|EmrZeppelin|"))
        # standard lost its only check here, so it has nothing left to run.
        self.assertEqual(['emr-apps'], list(groups))
        self.assertIn(CHECK + 'eks/EksEcrMirrorNightlyIntegrationTest', groups['emr-apps'])

    def test_addingACheckToAGroupRunsNoOtherGroup(self):
        added = CHECK + 'emr/EmrLivyNightlyIntegrationTest'
        change = self.replaced(SELECTOR, "APPS='/(EmrZeppelin|", "APPS='/(EmrLivy|EmrZeppelin|")
        self.assertEqual({'emr-apps': [added]}, self.select({**change, f'src/test/java/{added}.java': 'class X {}'}))

    def test_aSelectorChangeThatMovesNoCheckSelectsNothing(self):
        self.assertEqual({}, self.select(self.replaced(SELECTOR, '# Groups:', '# The groups:')))

    def test_aSelectorThatCannotBeComparedReachesEverything(self):
        write(self.root, SELECTOR, 'exit 1\n')
        self.addCleanup(git, self.root, 'reset', '-q', '--hard', 'HEAD^1')
        git(self.root, 'commit', '-qam', 'change')
        result = subprocess.run(['python3', SCOPE, 'HEAD^1'], cwd=self.root, capture_output=True, text=True, check=True)
        self.assertEqual('everything\n', result.stdout)

    def test_aServiceSelectsItsOwnChecks(self):
        self.assertEqual(['io/floci/aws/services/rds/RdsMysqlDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/rds/RdsService.java': '+x'}))

    def test_flociDuckSelectsTheChecksThatImportItAndItsConsumers(self):
        self.assertEqual(['io/floci/aws/services/cur/CurDailyEmissionAccountIsolationDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurNonDefaultAccountEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumRoleChainDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/floci/duck/FlociDuckManager.java': '+x'}))

    def test_redshiftSelectsTheServicesThatRunOnItsEngine(self):
        self.assertEqual(['io/floci/aws/services/firehose/FirehoseRedshiftDeliveryDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftCopyJobDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftS3AutoCopyDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumRoleChainDockerNightlyIntegrationTest',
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

    def test_anImageSettingSelectsItsServiceAndTheServicesThatReadIt(self):
        firehose = CHECK + 'firehose/FirehoseRedshiftDeliveryDockerNightlyIntegrationTest'
        for change in (self.replaced(YAML, 'postgres:16', 'postgres:17'),
                       self.replaced(CONFIG, 'postgres:16', 'postgres:17')):
            with self.subTest(change=list(change)):
                selected = self.e2e(change)
                self.assertTrue(set(RDS) <= set(selected))
                self.assertIn(firehose, selected)
                self.assertNotIn(CHECK + 'cur/ParquetEmitterDockerNightlyIntegrationTest', selected)

    def test_anImageSettingNothingElseReadsSelectsItsService(self):
        cur = sorted(name for name in E2E if '/services/cur/' in name)
        for change, expected in (
                (self.replaced(CONFIG, 'mysql:8.0', 'mysql:8.4'), RDS),
                (self.replaced(YAML, 'busybox:stable', 'busybox:1.37'), RDS),
                # An interface the service's own extends, and one nested in an Optional.
                (self.replaced(CONFIG, 'String duckImage();', '@WithDefault("duck:2") String duckImage();'), cur),
                (self.replaced(CONFIG, 'hue:{4;}', 'hue:{5;}'), []),
                (self.replaced(YAML, 'gethue/hue:4', 'gethue/hue:5'), []),
                (self.replaced(YAML, '    emr:\n', '    cur:\n      duck-image: duck:1\n    emr:\n'), cur)):
            with self.subTest(change=change):
                self.assertEqual(expected, self.e2e(change))

    def test_anImageSettingOfNoOneServiceSelectsEveryContainerCheck(self):
        for change in (self.replaced(YAML, 'network-helper:local', 'network-helper:1'),
                       self.replaced(YAML, 'floci/ui:1', 'floci/ui:2'),
                       self.replaced(CONFIG, 'helper:1', 'helper:2'),
                       self.replaced(CONFIG, 'String sharedImage();', '@WithDefault("a:1") String sharedImage();'),
                       {MAIN + '/config/Defaults.java': 'class Defaults { String IMAGE = "a:1"; }'},
                       {**self.replaced(YAML, 'gethue/hue:4', 'gethue/hue:5'),
                        MAIN + '/lifecycle/Hue.java': 'class Hue { String i = c.services().emr().hue().image(); }'}):
            with self.subTest(change=change):
                self.assertEqual(E2E, self.e2e(change))

    def test_aRemovedConfigFileSelectsEveryContainerCheck(self):
        self.assertEqual(E2E, self.e2e({YAML: None}))

    def test_aConfigChangeWithoutAnImageSelectsNoContainerCheck(self):
        for change in (self.replaced(YAML, 'rds:\n      enabled: true', 'rds:\n      enabled: false'),
                       self.replaced(YAML, 'imagebuilder:\n      enabled: true', 'imagebuilder:\n      enabled: false'),
                       self.replaced(YAML, '# the engine', '# the image of the engine'),
                       self.replaced(CONFIG, 'The image {@code', 'The Docker image {@code'),
                       self.replaced(CONFIG, 'CurServiceConfig cur();',
                                     'CurServiceConfig cur(); ImageBuilderServiceConfig imagebuilder();')):
            with self.subTest(change=change):
                self.assertEqual({}, self.select(change))

    def test_aDockerClassSelectsTheServicesThatReachIt(self):
        cur = sorted(name for name in E2E if '/services/cur/' in name)
        for name, expected in (('ContainerFiles', RDS), ('TarReader', RDS), ('FastPlan', cur)):
            with self.subTest(name=name):
                path = DOCKER + name + '.java'
                self.assertEqual(expected, self.e2e({path: BASE_FILES[path] + ' '}))

    def test_aDockerClassWithWiderReachSelectsEveryContainerCheck(self):
        for name in ('SharedTool', 'Unnamed', 'Listener'):
            with self.subTest(name=name):
                self.assertEqual(E2E, self.e2e({DOCKER + name + '.java': BASE_FILES[DOCKER + name + '.java'] + ' '}))
        self.assertEqual(E2E, self.e2e({DOCKER + 'TarReader.java': None}))

    def test_aDockerClassTheDnsServerUsesSelectsTheDnsChecks(self):
        dns = 'io/floci/aws/core/common/dns/ZoneDockerNightlyIntegrationTest'
        self.assertEqual([dns], self.e2e({f'src/test/java/{dns}.java': 'class X {}',
                                          DOCKER + 'BridgeAddress.java': 'class BridgeAddress { int a; }'}))

    def test_aLargeContainerSelectionIsSplit(self):
        added = {f'{TEST}/services/eks/Eks{n:02}DockerNightlyIntegrationTest.java': 'class X {}' for n in range(61)}
        jobs = run_selector(self.root, added)
        self.assertEqual(['docker-e2e-1', 'docker-e2e-2'], [job['name'] for job in jobs])
        self.assertEqual({'docker-e2e'}, {job['group'] for job in jobs})
        classes = [name for job in jobs for name in job['classes'].split()]
        self.assertEqual(sorted(path[len('src/test/java/'):-len('.java')] for path in added), sorted(classes))
        self.assertLessEqual(max(len(job['classes'].split()) for job in jobs), 31)

    def test_aSmallContainerSelectionIsOneJob(self):
        self.assertEqual(['docker-e2e'],
                         [job['name'] for job in run_selector(self.root, {MAIN + '/services/rds/A.java': 'class A {}'})])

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
        for name, timeout, names in jobs:
            with self.subTest(name=name):
                self.assertTrue(names)
                self.assertEqual(jobs[0][1], timeout)

    def test_theDockerE2eSplitNeverUsesMoreThanFourJobs(self):
        self.add_checks(300)
        self.assertEqual(4, len(self.e2e_jobs()))

    def test_theSameSelectionIsSplitTheSameWay(self):
        self.add_checks(150)
        self.assertEqual(run_selector(self.root), run_selector(self.root))
        change = self.every_container()
        self.assertEqual(run_selector(self.root, change), run_selector(self.root, change))

    def test_aSmallSelectionStaysInOneJob(self):
        self.add_checks(150)
        jobs = self.e2e_jobs({MAIN + '/services/rds/RdsService.java': '+x'})
        self.assertEqual(['docker-e2e'], [job[0] for job in jobs])
        self.assertEqual(['io/floci/aws/services/rds/RdsMysqlDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest'],
                         sorted(jobs[0][2]))

    def test_aJobTakesFortyChecksBeforeASecondJobStarts(self):
        self.add_checks(40 - len(E2E))
        self.assertEqual(['docker-e2e'], [job[0] for job in self.e2e_jobs(self.every_container())])
        write(self.root, f'{TEST}/services/bulk/OneMoreDockerNightlyIntegrationTest.java', 'class X {}')
        git(self.root, 'add', '-A')
        git(self.root, 'commit', '-qm', 'one more')
        self.addCleanup(git, self.root, 'reset', '-q', '--hard', 'HEAD^1')
        jobs = self.e2e_jobs(self.every_container())
        self.assertEqual(['docker-e2e-1', 'docker-e2e-2'], [job[0] for job in jobs])
        self.assertTrue(all(job[2] for job in jobs))

    def test_aProfileIsSplitOverJobsOnlyAtACut(self):
        added = self.add_checks(150)
        jobs = self.e2e_jobs()
        job_of = {name: job for job, _, names in jobs for name in names}
        spread = {}
        for name, profile in added.items():
            if profile is not None:
                spread.setdefault(profile, set()).add(job_of[name])
        # Consecutive slices of checks sorted by profile cut at most one profile at each of their boundaries.
        self.assertLessEqual(sum(len(names) - 1 for names in spread.values()), len(jobs) - 1)

    def test_theOtherGroupsAreTheSameWhateverTheDockerE2eSplit(self):
        self.add_checks(150)
        matrix = run_selector(self.root)
        self.assertEqual(['standard', 'docker-runner'], [entry['group'] for entry in matrix[:2]])
        self.assertEqual([{'name': 'standard', 'group': 'standard', 'timeout': 359,
                           'classes': 'io/floci/aws/services/eks/EksEcrMirrorNightlyIntegrationTest'},
                          {'name': 'docker-runner', 'group': 'docker-runner', 'timeout': 359,
                           'classes': 'io/floci/aws/services/emr/EmrDockerRunnerNightlyIntegrationTest'}], matrix[:2])

    def test_theWorkflowRunsEveryDockerE2eJob(self):
        workflow = (PATH.parent.parent / 'workflows' / 'nightly-checks.yml').read_text()
        self.assertIn("matrix.group == 'docker-e2e' && contains(matrix.classes, 'DynamoDbLocal", workflow)
        packaged = checks_steps()['Package Floci']
        java = PATH.parent.parent.parent / 'src' / 'test' / 'java'
        runs = [path.stem for path in java.rglob('*NightlyIntegrationTest.java')
                if 'new PackagedFloci(' in path.read_text()]
        self.assertTrue(runs)
        named = re.findall(r"contains\(matrix\.classes, '([^']+)'\)", packaged)
        self.assertEqual([], [name for name in runs if not any(part in name for part in named)])
        self.assertIn('maven_compile.py package', packaged)
        # One artifact per job: the group's name would collide across the docker-e2e jobs.
        self.assertIn('name: nightly-checks-${{ matrix.name }}', workflow)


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
        self.assertIn("CLASS_TIMEOUT_MINUTES: ${{ matrix.group == 'docker-e2e' && '20' || '0' }}", run)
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
# The selector's own SETUP_ONLY patterns for IAM, and the checks they name.
IAM_SETUP_ONLY_PATTERNS = re.findall(r"^    'iam:(.*)'$", BASE_FILES[SELECTOR].split('\nSETUP_ONLY=(', 1)[1]
                                     .split('\n)', 1)[0], re.M)
CONTAINER_CHECKS = {str(path.relative_to(TESTS))[:-len('.java')]: path.read_text()
                    for path in TESTS.rglob('*DockerNightlyIntegrationTest.java')}
IAM_SETUP_ONLY = {name for name in CONTAINER_CHECKS
                  if any(re.search(pattern, name) for pattern in IAM_SETUP_ONLY_PATTERNS)}


class RealChecksTest(unittest.TestCase):
    """The selection over the repository's own nightly checks."""

    @classmethod
    def setUpClass(cls):
        cls.root = repository(cls, {SELECTOR: BASE_FILES[SELECTOR], SCOPE: BASE_FILES[SCOPE],
                                    **{str(path.relative_to(ROOT)): path.read_text()
                                       for path in TESTS.rglob('*NightlyIntegrationTest.java')}})

    def select(self, changed=None):
        changes = None if changed is None else {
            path: (ROOT / path).read_text() + '// changed\n' if (ROOT / path).is_file() else 'changed'
            for path in changed}
        return {name for job in run_selector(self.root, changes) if job['group'] == 'docker-e2e'
                for name in job['classes'].split()}

    def test_an_iam_change_leaves_out_the_checks_that_only_create_a_role(self):
        importing = {name for name, text in CONTAINER_CHECKS.items() if '\nimport io.floci.aws.services.iam.' in text}
        for pattern in IAM_SETUP_ONLY_PATTERNS:
            with self.subTest(pattern=pattern):
                self.assertTrue(any(re.search(pattern, name) for name in importing))
        self.assertTrue(IAM_SETUP_ONLY)
        self.assertEqual(importing - IAM_SETUP_ONLY | {CHECK + 'eks/EksIrsaDockerNightlyIntegrationTest'},
                         self.select([MAIN + '/services/iam/IamService.java']))

    def test_an_iam_change_runs_the_checks_of_what_iam_decides(self):
        selected = self.select([MAIN + '/services/iam/IamService.java'])
        for name in ('eks/EksIrsa', 'lambdaweb/LambdaWebDataPlane', 'redshift/RedshiftInterceptorIamRoleEnforced'):
            with self.subTest(name=name):
                self.assertIn(CHECK + name + 'DockerNightlyIntegrationTest', selected)

    def test_a_check_that_only_creates_a_role_runs_for_its_own_change_and_service(self):
        for name in sorted(IAM_SETUP_ONLY):
            service = name[len(CHECK):].split('/')[0]
            with self.subTest(name=name):
                self.assertIn(name, self.select([f'src/test/java/{name}.java']))
                self.assertIn(name, self.select([f'{MAIN}/services/iam/IamService.java',
                                                 f'{MAIN}/services/{service}/Service.java']))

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
               if key not in ('BASE', 'GITHUB_OUTPUT')}
        result = subprocess.run(['bash', '.github/ci/select-nightly-checks.sh'], cwd=ROOT,
                                env=env, capture_output=True, text=True, check=True)
        jobs = [group for group in json.loads(result.stdout) if group['group'] == 'docker-e2e']
        self.assertTrue(2 <= len(jobs) <= 4)
        self.assertEqual(['docker-e2e-%d' % number for number in range(1, len(jobs) + 1)],
                         [job['name'] for job in jobs])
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
               if key not in ('BASE', 'GITHUB_OUTPUT')}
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
