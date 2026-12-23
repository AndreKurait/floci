"""Readiness checks must survive registration latency without hiding API errors."""
import hashlib
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

import lambda_vpc_smoke


spec = importlib.util.spec_from_file_location(
    "smoke_ssm_agent", Path(__file__).with_name("smoke-ssm-agent.py")
)
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)


class AgentReadinessTest(unittest.TestCase):
    def setUp(self):
        self.instance = "i-0123456789abcdef0"
        self.node = {
            "InstanceId": self.instance, "AgentVersion": smoke.AGENT_VERSION, "PingStatus": "Online",
        }
        self.subject = smoke.Smoke.__new__(smoke.Smoke)
        self.subject.aws = Mock(return_value={"InstanceInformationList": [self.node]})

    def test_ready_requires_the_requested_instance(self):
        self.assertEqual(self.node, self.subject.registered_agent(self.instance))
        self.subject.aws.assert_called_once_with(
            "ssm", "describe-instance-information",
            Filters=[{"Key": "InstanceIds", "Values": [self.instance]}],
        )

    def test_unregistered_instance_is_not_ready(self):
        self.subject.aws.side_effect = subprocess.CalledProcessError(
            254, ["aws"], stderr="An error occurred (InvalidInstanceId) when calling "
            "the DescribeInstanceInformation operation: Instance is not registered.",
        )
        self.assertIsNone(self.subject.registered_agent(self.instance))

    def test_other_api_errors_propagate(self):
        for code in ("AccessDeniedException", "InvalidFilterKey", "ThrottlingException"):
            with self.subTest(code=code):
                error = subprocess.CalledProcessError(
                    254, ["aws"], stderr=f"An error occurred ({code}) when calling "
                    "the DescribeInstanceInformation operation: failed",
                )
                self.subject.aws.side_effect = error
                with self.assertRaises(subprocess.CalledProcessError) as observed:
                    self.subject.registered_agent(self.instance)
                self.assertIs(error, observed.exception)

    def test_empty_inventory_is_not_ready(self):
        self.subject.aws.return_value = {"InstanceInformationList": []}
        self.assertIsNone(self.subject.registered_agent(self.instance))

    def test_offline_agent_is_not_ready(self):
        self.node["PingStatus"] = "ConnectionLost"
        self.assertIsNone(self.subject.registered_agent(self.instance))

    def test_foreign_instance_does_not_satisfy_readiness(self):
        self.node["InstanceId"] = "i-11111111111111111"
        with self.assertRaises(ValueError):
            self.subject.registered_agent(self.instance)

    def test_multiple_nodes_do_not_satisfy_readiness(self):
        self.subject.aws.return_value = {"InstanceInformationList": [self.node, self.node]}
        with self.assertRaises(ValueError):
            self.subject.registered_agent(self.instance)

    def test_unexpected_agent_version_is_rejected(self):
        self.node["AgentVersion"] = "0.0.0.0"
        with self.assertRaises(ValueError):
            self.subject.registered_agent(self.instance)


class IdentityRegistrationTest(unittest.TestCase):
    boot = "2026-11-15T05:11:50.000000000Z"
    fresh = ("2026-11-15 05:11:50.8173 INFO [EC2Identity] "
             "No registration info found for ec2 instance, attempting registration")
    success = "2026-11-15 05:11:51.0000 INFO [EC2Identity] EC2 registration was successful."

    def test_fresh_current_boot_success_is_qualified(self):
        self.assertEqual(self.success, smoke.successful_identity_registration(
            self.fresh + "\n" + self.success, self.boot))

    def test_passing_old_smoke_profile_connection_is_not_registration(self):
        log = self.fresh + "\n" + (
            "2026-11-15 05:11:50.9844 ERROR [Registrar] failed to register identity: "
            "AccessDeniedException: The request must identify its running EC2 instance.\n"
            "2026-11-15 05:11:50.9844 INFO [amazon-ssm-agent] "
            "Registration attempted. Resuming core agent startup.\n"
            "2026-11-15 05:11:51.1058 INFO EC2RoleProvider "
            "Successfully connected with instance profile role credentials")
        self.assertIsNone(smoke.successful_identity_registration(log, self.boot))

    def test_cached_old_or_unattributed_success_is_rejected(self):
        for log in (self.success, self.success + "\n" + self.fresh,
                    self.fresh.replace("05:11", "04:11") + "\n" + self.success,
                    self.fresh + "\n" + self.success.replace("05:11", "04:11"),
                    self.fresh + "\n" + self.success.replace("[EC2Identity]", "[Other]"),
                    self.fresh + "\n" + self.success + " unexpected suffix"):
            with self.subTest(log=log):
                self.assertIsNone(smoke.successful_identity_registration(log, self.boot))

    def test_success_timestamp_must_follow_fresh_event(self):
        success_before_fresh = self.success.replace("05:11:51.0000", "05:11:50.8000")
        self.assertIsNone(smoke.successful_identity_registration(
            self.fresh + "\n" + success_before_fresh, self.boot))

    def test_guest_replacement_restart_or_stop_is_rejected_before_read(self):
        subject = smoke.Smoke.__new__(smoke.Smoke)
        subject.guest = "owned-guest"
        subject.guest_boot = {"Id": "exact-id", "StartedAt": self.boot}
        for current in (
                {"Id": "other", "State": {"StartedAt": self.boot, "Running": True}},
                {"Id": "exact-id", "State": {"StartedAt": "new-boot", "Running": True}},
                {"Id": "exact-id", "State": {"StartedAt": self.boot, "Running": False}}):
            with patch.object(smoke, "inspect", return_value=current), patch.object(smoke, "docker") as run:
                with self.assertRaises(ValueError):
                    subject.identity_registration()
                run.assert_not_called()

    def test_log_read_failure_propagates(self):
        subject = smoke.Smoke.__new__(smoke.Smoke)
        subject.guest = "owned-guest"
        subject.guest_boot = {"Id": "exact-id", "StartedAt": self.boot}
        current = {"Id": "exact-id", "State": {"StartedAt": self.boot, "Running": True}}
        with patch.object(smoke, "inspect", return_value=current), patch.object(
                smoke, "docker", side_effect=subprocess.CalledProcessError(1, ["docker", "exec"])):
            with self.assertRaises(subprocess.CalledProcessError):
                subject.identity_registration()


class NativeImageCliTest(unittest.TestCase):
    def setUp(self):
        self.subject = smoke.Smoke.__new__(smoke.Smoke)
        self.subject.cli = "owned-cli-fixture"

    def test_signed_calls_use_the_separate_fixture_and_local_credentials(self):
        with patch.object(smoke, "docker", return_value=Mock(stdout='{"Account":"000000000000"}')) as run:
            self.assertEqual({"Account": "000000000000"}, self.subject.aws("sts", "get-caller-identity"))
        arguments = run.call_args.args
        self.assertIn("owned-cli-fixture", arguments)
        for value in (
            "AWS_ACCESS_KEY_ID=test", "AWS_SECRET_ACCESS_KEY=test", "AWS_SESSION_TOKEN=",
            "AWS_EC2_METADATA_DISABLED=true", "AWS_CONFIG_FILE=/dev/null",
            "AWS_SHARED_CREDENTIALS_FILE=/dev/null", "AWS_CA_BUNDLE=/floci-root-ca.crt",
            "https://localhost:4566",
        ):
            self.assertIn(value, arguments)
        self.assertNotIn("--no-verify-ssl", arguments)

    def test_cli_failure_cannot_be_reported_as_an_empty_success(self):
        error = subprocess.CalledProcessError(254, ["aws"], stderr="AccessDenied")
        with patch.object(smoke, "docker", side_effect=error):
            with self.assertRaises(subprocess.CalledProcessError) as observed:
                self.subject.aws("iam", "create-role", RoleName="example")
        self.assertIs(error, observed.exception)


class DefaultHostManagementTest(unittest.TestCase):
    def setUp(self):
        self.subject = smoke.Smoke.__new__(smoke.Smoke)

    def test_it_is_turned_on_with_a_role_named(self):
        self.subject.aws = Mock()
        self.subject.turn_on_default_host_management()
        self.subject.aws.assert_called_once_with(
            "ssm", "update-service-setting",
            SettingId="/ssm/managed-instance/default-ec2-instance-management-role",
            SettingValue="service-role/AWSSystemsManagerDefaultEC2InstanceManagementRole",
        )

    def test_it_is_on_before_the_instance_launches(self):
        self.subject.owner = "owned-fixture"
        self.subject.server = "owned-fixture-server"
        self.subject.created = {"subnet": "subnet-1", "group": "sg-1"}
        self.subject.record = {}
        self.subject.prepare_vpc = Mock()
        launch = RuntimeError("stopped at the launch")
        operations = []

        def aws(service, operation, *arguments, **parameters):
            operations.append(operation)
            if operation == "run-instances":
                raise launch
            if operation == "create-association":
                return {"AssociationDescription": {"AssociationId": "association-1"}}
            return {}

        self.subject.aws = aws
        with patch.object(smoke, "docker", return_value=Mock(stdout="-----END CERTIFICATE-----\n")):
            with self.assertRaises(RuntimeError) as observed:
                self.subject.exercise()
        self.assertIs(launch, observed.exception)
        self.assertIn("update-service-setting", operations)
        self.assertLess(operations.index("update-service-setting"), operations.index("run-instances"))


class AllocationCleanupTest(unittest.TestCase):
    def test_accepted_stack_with_lost_create_response_is_deleted_by_name(self):
        self.check_stack_cleanup("create-stack", False)

    def test_stack_wait_failure_still_deletes_by_known_name(self):
        self.check_stack_cleanup("wait", False)

    def test_cleanup_failure_preserves_the_original_create_error(self):
        self.check_stack_cleanup("create-stack", True)

    def check_stack_cleanup(self, failing_operation, cleanup_fails):
        with tempfile.TemporaryDirectory() as directory:
            subject = Mock(owner="owned-fixture", output=Path(directory), record={})
            primary = RuntimeError("accepted request lost its response")
            deleted = []

            def aws(service, operation, *arguments, **parameters):
                if operation == "delete-stack":
                    deleted.append(parameters["StackName"])
                    if cleanup_fails:
                        raise RuntimeError("cleanup unavailable")
                elif operation == "describe-stack-events":
                    return {"StackEvents": []}
                elif operation == failing_operation and arguments != ("stack-delete-complete",):
                    raise primary
                return {"StackId": "returned-stack-id"}

            subject.aws.side_effect = aws
            with patch.object(lambda_vpc_smoke, "template", return_value={}):
                with self.assertRaises(RuntimeError) as observed:
                    lambda_vpc_smoke.exercise_lambda_vpc(subject, Mock())
            self.assertIs(primary, observed.exception)
            self.assertEqual(["owned-fixture-lambda"], deleted)
            result = subject.record["lambda_vpc"]
            self.assertEqual(not cleanup_fails, result["stack_deleted"])
            if cleanup_fails:
                self.assertIn("cleanup unavailable", result["cleanup_error"])
                self.assertIn("cleanup unavailable", primary.__notes__[0])

    def test_build_log_failure_still_removes_the_created_guest_image(self):
        with tempfile.TemporaryDirectory() as directory:
            subject = smoke.Smoke.__new__(smoke.Smoke)
            subject.owner = "owned-fixture"
            subject.image = subject.helper = "example@sha256:digest"
            subject.work = Path(directory)
            subject.output = Mock()
            subject.output.__truediv__ = Mock(return_value=Mock())
            subject.output.__truediv__.return_value.write_text.side_effect = OSError("disk full")
            subject.guest_image = "owned-fixture-guest"
            subject.guest = None
            subject.cli, subject.server, subject.network = "cli", "server", "network"
            subject.created = {}
            subject.record = {"cleanup_errors": []}
            subject.before, subject.daemon = {}, "daemon"
            package = b"test package"
            response = Mock()
            response.__enter__ = Mock(return_value=Mock(read=Mock(return_value=package)))
            response.__exit__ = Mock(return_value=False)

            def docker(*arguments, **options):
                if arguments[:2] == ("info", "--format"):
                    return Mock(stdout="amd64" if arguments[2] == "{{.Architecture}}" else "daemon")
                if arguments[:2] == ("context", "inspect"):
                    return Mock(stdout="unix:///test.sock")
                return Mock(stdout="", stderr="", returncode=1 if "inspect" in arguments else 0)

            with patch.object(smoke, "docker", side_effect=docker) as commands, \
                    patch.object(smoke, "footprint", return_value={}), \
                    patch.object(smoke.os, "environ", {"DOCKER_HOST": "unix:///test.sock"}), \
                    patch.object(smoke, "AGENT_SHA256", hashlib.sha256(package).hexdigest()), \
                    patch.object(smoke.urllib.request, "urlopen", return_value=response):
                try:
                    with self.assertRaisesRegex(OSError, "disk full"):
                        subject.prepare()
                finally:
                    subject.cleanup()
                commands.assert_any_call("image", "rm", "owned-fixture-guest")
            self.assertTrue(subject.record["cleanup_passed"])

class DockerContextTest(unittest.TestCase):
    def test_remote_context_is_rejected_before_download_or_build(self):
        for endpoint in ("ssh://remote", "tcp://remote:2376", ""):
            with self.subTest(endpoint=endpoint), patch.dict(os.environ, {}, clear=True):
                subject = smoke.Smoke.__new__(smoke.Smoke)
                subject.image = subject.helper = "example@sha256:abc"
                def run(*args, **kwargs):
                    return Mock(stdout="x86_64" if args[0] == "info" else endpoint)
                with patch.object(smoke, "docker", side_effect=run) as docker, \
                        patch.object(smoke.urllib.request, "urlopen", side_effect=AssertionError("download started")):
                    with self.assertRaisesRegex(ValueError, "local Docker daemon"):
                        subject.prepare()
                self.assertEqual(["info", "context"], [call.args[0] for call in docker.call_args_list])

    def test_resolved_endpoint_is_used_instead_of_environment_hint(self):
        subject = smoke.Smoke.__new__(smoke.Smoke)
        subject.image = subject.helper = "example@sha256:abc"
        stop = RuntimeError("admitted local endpoint")
        with patch.dict(os.environ, {"DOCKER_HOST": "tcp://ignored:2376", "DOCKER_CONTEXT": "local"}), \
                patch.object(smoke, "docker", side_effect=[Mock(stdout="x86_64"), Mock(stdout="unix:///local.sock")]) as docker, \
                patch.object(smoke.urllib.request, "urlopen", side_effect=stop):
            with self.assertRaises(RuntimeError) as observed:
                subject.prepare()
        self.assertIs(stop, observed.exception)
        self.assertEqual(("context", "inspect", "--format", "{{.Endpoints.docker.Host}}"), docker.call_args.args)

    def test_context_resolution_failure_propagates(self):
        subject = smoke.Smoke.__new__(smoke.Smoke)
        subject.image = subject.helper = "example@sha256:abc"
        error = subprocess.CalledProcessError(1, ["docker", "context", "inspect"])
        with patch.object(smoke, "docker", side_effect=[Mock(stdout="x86_64"), error]), \
                patch.object(smoke.urllib.request, "urlopen", side_effect=AssertionError("download started")):
            with self.assertRaises(subprocess.CalledProcessError) as observed:
                subject.prepare()
        self.assertIs(error, observed.exception)


class CancellationAdmissionTest(unittest.TestCase):
    def test_ready_file_does_not_admit_cancellation_without_reader(self):
        subject = smoke.Smoke.__new__(smoke.Smoke)
        subject.created = {"instance": "i-example"}
        subject.guest = "owned-guest"
        subject.record = {}
        subject.aws = Mock(return_value={"Command": {"CommandId": "command"}})
        def observe(description, predicate, **kwargs):
            self.assertFalse(predicate(), "ready marker alone admitted cancellation")
            raise TimeoutError("no reader")
        def execute(*args, **kwargs):
            # Run the actual admission shell against a real FIFO and ready marker.
            with tempfile.TemporaryDirectory() as directory:
                fifo = Path(directory) / "input.fifo"
                ready = Path(directory) / "ready"
                os.mkfifo(fifo)
                ready.touch()
                return subprocess.run(["/bin/sh", "-ec", args[4], "admission", str(fifo), str(ready)],
                                      capture_output=True, text=True, timeout=5)
        with patch.object(smoke, "docker", side_effect=execute), patch.object(smoke, "wait_for", side_effect=observe):
            with self.assertRaisesRegex(TimeoutError, "no reader"):
                smoke.exercise_cancellation(subject)
        self.assertEqual(["send-command"], [call.args[1] for call in subject.aws.call_args_list])
        self.assertNotIn("native_cancellation_qualified", subject.record)

    def test_actual_fifo_reader_is_admitted_and_disappearance_revokes_admission(self):
        with tempfile.TemporaryDirectory() as directory:
            fifo, other, ready = [Path(directory) / name for name in ("input.fifo", "other.fifo", "ready")]
            os.mkfifo(fifo)
            os.mkfifo(other)
            ready.touch()
            def admitted(path=fifo):
                return subprocess.run(["/bin/sh", "-ec", smoke.FIFO_READER, "admission", str(path), str(ready)],
                                      capture_output=True, timeout=5).returncode == 0
            self.assertFalse(admitted())
            with subprocess.Popen(["cat", str(fifo)], stdout=subprocess.DEVNULL) as reader:
                try:
                    self.assertTrue(smoke.wait_for("cat did not start", admitted, seconds=5))
                    self.assertFalse(admitted(other))
                finally:
                    reader.terminate()
                    reader.wait(timeout=5)
            self.assertFalse(admitted())


if __name__ == "__main__":
    unittest.main()
