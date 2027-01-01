"""Exercise IAM gate selection without contacting the live AWS reference."""
import importlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest


class IamDataVerifyTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.calls = self.directory / "calls"
        self.make = self.directory / "make"
        self.make.write_text(
            '#!/bin/sh\nprintf "%s\\n" "$*" >> "$CALLS"\n'
            '[ "$*" != "--no-print-directory $FAIL_TARGET" ]\n'
        )
        self.make.chmod(0o700)

    def run_gate(self, *arguments, fail_target=""):
        result = subprocess.run(
            ["make", "--no-print-directory", "iam-data-verify", f"MAKE={self.make}", *arguments],
            cwd=Path(__file__).resolve().parents[2],
            env={**os.environ, "CALLS": str(self.calls), "FAIL_TARGET": fail_target},
            text=True, capture_output=True,
        )
        calls = self.calls.read_text().splitlines() if self.calls.exists() else []
        return result, [line.split()[-1] for line in calls]

    def changed_file(self, text):
        path = self.directory / "changed"
        path.write_text(text)
        return f"CHANGED_FILE={path}"

    def test_large_diff_selects_only_affected_check(self):
        paths = "".join(f"src/test/unrelated/path_{index}.java\n" for index in range(10000))
        paths += "src/main/resources/aws/iam-service-namespaces.json\n"
        self.assertGreater(len(paths), 131072)
        result, calls = self.run_gate(self.changed_file(paths))
        self.assertEqual(0, result.returncode, result.stderr)
        # The passed roles, tag on create and request resources generators read every namespace of the table, and the
        # global condition keys one reads it for the gateway endpoint services.
        self.assertCountEqual(["iam-namespaces-verify", "iam-passed-roles-verify", "iam-tag-on-create-verify",
                          "iam-request-resources-verify", "iam-global-condition-keys-verify"], calls)

    def test_unrelated_diff_runs_no_checks(self):
        result, calls = self.run_gate(self.changed_file("docs/index.md\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual([], calls)

    def test_empty_diff_keeps_full_verification(self):
        result, calls = self.run_gate(self.changed_file(""))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(73, len(calls))

    def test_weekly_run_checks_every_file(self):
        result, calls = self.run_gate()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(73, len(calls))

    def test_the_cloudtrail_s3_data_events_check_covers_its_fetcher(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/fetch_cloudtrail_s3_data_events.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["cloudtrail-s3-data-events-verify"], calls)

    def test_the_cloudtrail_read_only_operations_check_covers_its_generator_and_the_one_it_reads_with(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_cloudtrail_read_only_operations.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["cloudtrail-read-only-operations-verify"], calls)
        self.calls.unlink()
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_cloudtrail_s3_data_events.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["cloudtrail-s3-data-events-verify", "cloudtrail-read-only-operations-verify"],
                              calls)

    def test_the_cloudwatch_otel_enrichment_check_covers_its_generator(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_cloudwatch_otel_enrichment.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["cloudwatch-otel-enrichment-verify"], calls)

    def test_the_elasticache_otel_metrics_check_covers_its_generator(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_elasticache_otel_metrics.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["elasticache-otel-metrics-verify"], calls)

    def test_the_bcm_data_exports_tables_check_covers_its_generator(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_bcm_data_exports_tables.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["bcm-data-exports-tables-verify"], calls)

    def test_the_aps_prometheus_apis_check_covers_its_generator(self):
        # The quota, default scraper configuration, scraper access entry and EKS access policy generators read
        # pages with this generator's helpers, so they are verified with it; so are the documented routes, whose APS fetcher joins this generator's table,
        # and every table reading them, the resource policy requirements among them, and the STS policy ARN answers,
        # whose fetcher places them by the request resources generator's format pattern, with the two fetchers reading
        # the suite's checks through it.
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_aps_prometheus_apis.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["iam-authorized-actions-verify", "iam-passed-roles-verify",
                          "iam-passed-network-connectors-verify", "iam-tag-on-create-verify",
                          "iam-request-resources-verify", "iam-tagging-api-actions-verify",
                          "s3control-tag-condition-keys-verify", "request-condition-keys-verify",
                          "documented-routes-verify", "aps-prometheus-apis-verify",
                          "aps-quotas-verify", "aps-default-scraper-configuration-verify",
                          "aps-eks-access-entry-verify", "eks-access-policy-permissions-verify",
                          "aps-scraper-limitations-verify", "aps-cloudwatch-metrics-verify",
                          "sts-session-limits-verify",
                          "resource-policy-requirements-verify",
                          "iam-principal-refusals-verify", "sts-policy-arn-answers-verify"], calls)

    def test_the_documented_routes_check_covers_the_aps_routes_fetcher(self):
        for path in ("tools/aws/fetch_aps_prometheus_routes.py", "tools/aws/sources/aps-prometheus-routes.json"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("documented-routes-verify", calls, path)
            self.assertIn("iam-request-resources-verify", calls, path)
            self.assertIn("resource-policy-requirements-verify", calls, path)

    def test_the_aps_quotas_check_covers_its_generator(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_aps_quotas.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["aps-quotas-verify"], calls)

    def test_the_aps_default_scraper_configuration_check_covers_its_generator(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_aps_default_scraper_configuration.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["aps-default-scraper-configuration-verify"], calls)

    def test_the_aps_eks_access_entry_check_covers_its_generator_and_the_botocore_it_reads(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_aps_eks_access_entry.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        # The access policy permissions generator imports its page and botocore helpers, so it is verified too.
        self.assertCountEqual(["aps-eks-access-entry-verify", "eks-access-policy-permissions-verify"], calls)
        # The modes are checked against botocore's EKS model at the pinned version, read through these modules.
        for path in ("tools/aws/requirements.txt", "tools/aws/request_shapes.py", "tools/aws/regen_partitions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("aps-eks-access-entry-verify", calls, path)

    def test_the_eks_access_policy_permissions_check_covers_its_generator_and_the_rules_it_keys_by(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_eks_access_policy_permissions.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["eks-access-policy-permissions-verify"], calls)
        # Its rules are keyed as the AMP guide prints an access entry policy's, so a change there verifies it too.
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("src/main/resources/aws/aps-eks-access-entry.json\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("eks-access-policy-permissions-verify", calls)
        # Its access scopes are named as botocore's EKS model names them, so a botocore bump verifies it too.
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("tools/aws/requirements.txt\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("eks-access-policy-permissions-verify", calls)
        # Its page and botocore helpers are the access entry generator's, so a change there verifies it too.
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_aps_eks_access_entry.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("eks-access-policy-permissions-verify", calls)

    def test_the_aps_scraper_limitations_check_covers_its_generator(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_aps_scraper_limitations.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["aps-scraper-limitations-verify"], calls)

    def test_the_aps_cloudwatch_metrics_check_covers_its_generator_and_the_enrichment_table(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_aps_cloudwatch_metrics.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["aps-cloudwatch-metrics-verify"], calls)
        result, calls = self.run_gate(self.changed_file("src/main/resources/aws/cloudwatch-otel-enrichment.json\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("aps-cloudwatch-metrics-verify", calls)

    def test_the_public_access_trusted_keys_check_covers_its_fetcher_and_generator(self):
        for path in ("tools/aws/fetch_public_access_trusted_keys.py", "tools/aws/regen_public_access_trusted_keys.py",
                     "tools/aws/sources/public-access-trusted-keys.json"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["public-access-trusted-keys-verify"], calls, path)

    def test_the_iot_policy_variables_check_covers_its_fetcher_and_generator(self):
        for path in ("tools/aws/fetch_iot_policy_variables.py", "tools/aws/regen_iot_policy_variables.py",
                     "tools/aws/sources/iot-policy-variables.json"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["iot-policy-variables-verify"], calls, path)

    def test_the_iam_global_condition_keys_check_covers_its_fetcher_and_generator(self):
        for path in ("tools/aws/fetch_iam_global_condition_keys.py", "tools/aws/regen_iam_global_condition_keys.py",
                     "tools/aws/sources/iam-global-condition-keys.json"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["iam-global-condition-keys-verify"], calls, path)

    def test_the_sns_source_owner_check_covers_its_files_and_each_starts_the_workflow(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/sns-publisher-keys.json", "tools/aws/sources/sns-source-keys.json",
                     "tools/aws/fetch_sns_source_keys.py", "tools/aws/test_fetch_sns_source_keys.py",
                     "tools/aws/regen_sns_publisher_keys.py", "tools/aws/test_regen_sns_publisher_keys.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            # The Lambda permission outputs, SNS default topic policy and service principal grants fetchers walk their
            # guides with the SNS source keys fetcher's helpers, so a change to that fetcher is a change to theirs too.
            if path == "tools/aws/fetch_sns_source_keys.py":
                for check in ("sns-source-owner-verify", "lambda-permission-conditions-verify",
                              "sns-default-topic-policy-verify", "iam-authorized-actions-verify"):
                    self.assertIn(check, calls, path)
            else:
                self.assertCountEqual(["sns-source-owner-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_lambda_permission_conditions_check_covers_its_files_and_each_starts_the_workflow(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/lambda-permission-conditions.json",
                     "tools/aws/sources/lambda-permission-outputs.json", "tools/aws/fetch_lambda_permission_outputs.py",
                     "tools/aws/test_fetch_lambda_permission_outputs.py",
                     "tools/aws/regen_lambda_permission_conditions.py",
                     "tools/aws/test_regen_lambda_permission_conditions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["lambda-permission-conditions-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_sns_default_topic_policy_check_covers_its_files_and_each_starts_the_workflow(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/sns-default-topic-policy.json",
                     "tools/aws/sources/sns-default-topic-policy.json", "tools/aws/fetch_sns_default_topic_policy.py",
                     "tools/aws/test_fetch_sns_default_topic_policy.py", "tools/aws/regen_sns_default_topic_policy.py",
                     "tools/aws/test_regen_sns_default_topic_policy.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["sns-default-topic-policy-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_a_module_a_listed_script_imports_at_any_depth_selects_its_checks(self):
        # No list names the API Gateway ARN formats fetcher; the authorized-actions generator imports it through
        # another module, and the generators that import that generator read it too.
        result, calls = self.run_gate(self.changed_file("tools/aws/fetch_apigateway_arn_formats.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        for check in ("iam-authorized-actions-verify", "iam-passed-roles-verify", "iam-tag-on-create-verify",
                      "iam-request-resources-verify", "request-condition-keys-verify", "sts-session-limits-verify"):
            self.assertIn(check, calls)
        self.assertNotIn("iam-namespaces-verify", calls)
        self.assertNotIn("iam-global-condition-keys-verify", calls)

    def test_a_shared_helper_selects_the_checks_of_every_script_importing_it(self):
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("tools/aws/request_shapes.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("iam-global-condition-keys-verify", calls)
        self.assertIn("public-access-trusted-keys-verify", calls)
        self.assertNotIn("iam-namespaces-verify", calls)

    def test_a_module_no_listed_script_imports_selects_no_check(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/regen_eks_addon_versions.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual([], calls)

    def assert_covers_every_source_vendored(self, generator_name, check, fetcher_expected):
        """Each module the generator imports to vendor an AWS source, at its top or where it reads the source, with its
        vendored file and its tests, selects the generator's check and is a path the workflow runs on, and its tests
        run with the generator's."""
        root = Path(__file__).resolve().parents[2]
        generator = (root / f"tools/aws/{generator_name}.py").read_text(encoding="utf-8")
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        fetchers = sorted(set(re.findall(r"^\s*import (fetch_\w+)$", generator, re.M)))
        self.assertIn(fetcher_expected, fetchers)
        tests = subprocess.run(["make", "--no-print-directory", "-n", f"{check}-test"], cwd=root,
                               text=True, capture_output=True, check=True).stdout.split()
        self.assertIn(f"tools/aws/test_{generator_name}.py", tests)
        for fetcher in fetchers:
            output = Path(importlib.import_module(fetcher).OUTPUT).resolve().relative_to(root)
            for path in (str(output), f"tools/aws/{fetcher}.py", f"tools/aws/test_{fetcher}.py"):
                self.calls.unlink(missing_ok=True)
                result, calls = self.run_gate(self.changed_file(path + "\n"))
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn(f"{check}-verify", calls, path)
                self.assertIn(f"      - '{path}'\n", workflow, path)
            self.assertIn(f"tools/aws/test_{fetcher}.py", tests, fetcher)

    def test_the_request_resources_check_covers_every_page_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_iam_request_resources", "iam-request-resources",
                                                 "fetch_dms_tag_keys")

    def test_the_authorized_actions_check_covers_every_page_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_iam_authorized_actions", "iam-authorized-actions",
                                                 "fetch_s3_conditional_requests")

    def test_the_authorized_actions_check_covers_the_managed_policy_documents_its_generator_reads(self):
        """The generator reads the actions of the managed policy a guide names from the catalog's documents."""
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        path = "src/main/resources/iam/managed-policy-documents.json"
        result, calls = self.run_gate(self.changed_file(path + "\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("iam-authorized-actions-verify", calls)
        self.assertIn(f"      - '{path}'\n", workflow)

    def test_the_authorized_actions_check_covers_the_botocore_its_generator_reads(self):
        """Each module the generator reads botocore's models through, and the pin naming that botocore, selects its
        check."""
        root = Path(__file__).resolve().parents[2]
        generator = (root / "tools/aws/regen_iam_authorized_actions.py").read_text(encoding="utf-8")
        modules = sorted(set(re.findall(r"^\s*(?:from|import) (regen_\w+)", generator, re.M)))
        self.assertIn("regen_rest_routes", modules)
        for path in [f"tools/aws/{module}.py" for module in modules] + ["tools/aws/requirements.txt"]:
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("iam-authorized-actions-verify", calls, path)

    def test_the_reader_of_the_namespaces_selects_each_check_reading_them_and_starts_the_workflow(self):
        """The passed-roles, tag-on-create and request-resources generators read every namespace of the vendored index
        through one reader, so a change to it selects each check and starts the workflow."""
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/served_namespaces.py", "tools/aws/test_served_namespaces.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            for check in ("iam-passed-roles", "iam-tag-on-create", "iam-request-resources"):
                self.assertIn(f"{check}-verify", calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_request_resources_check_covers_each_table_its_generator_reads(self):
        """The generator leaves what these tables read out of the resources, as the roles an operation passes."""
        for table in ("iam-passed-roles", "iam-passed-network-connectors", "iam-tag-on-create",
                      "iam-authorized-actions", "rest-routes"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(f"src/main/resources/aws/{table}.json\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("iam-request-resources-verify", calls, table)

    def test_the_authorized_actions_check_covers_the_helper_its_dynamodb_fetcher_imports(self):
        result, calls = self.run_gate(self.changed_file("tools/aws/fetch_dynamodb_permissions.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("iam-authorized-actions-verify", calls)

    def test_the_dynamodb_condition_keys_check_covers_the_emulator_source_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_dynamodb_condition_keys", "dynamodb-condition-keys",
                                                 "fetch_dynamodb_request_keys")

    def test_the_kms_request_shapes_check_covers_the_page_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_kms_shapes", "kms-request-shapes",
                                                 "fetch_kms_parameter_windows")

    def test_the_codeartifact_request_shapes_check_covers_the_page_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_codeartifact_shapes", "codeartifact-request-shapes",
                                                 "fetch_codeartifact_token_lifetimes")

    def test_the_codeartifact_request_shapes_check_covers_the_helpers_its_fetcher_imports(self):
        for path in ("tools/aws/fetch_iam_identifiers.py", "tools/aws/fetch_sqs_redrive_permissions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("codeartifact-request-shapes-verify", calls, path)

    def test_the_sts_session_limits_check_covers_the_page_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_sts_shapes", "sts-session-limits", "fetch_sts_session_limits")

    def test_the_sts_session_limits_check_covers_the_helpers_its_fetcher_imports(self):
        for path in ("tools/aws/fetch_iam_identifiers.py", "tools/aws/fetch_sqs_redrive_permissions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("sts-session-limits-verify", calls, path)

    def test_the_kms_request_shapes_check_covers_the_helpers_its_fetcher_imports(self):
        for path in ("tools/aws/fetch_iam_identifiers.py", "tools/aws/fetch_sqs_redrive_permissions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("kms-request-shapes-verify", calls, path)

    def test_the_tag_on_create_check_covers_every_source_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_iam_tag_on_create", "iam-tag-on-create",
                                                 "fetch_tag_member_descriptions")

    def test_the_tagging_api_actions_check_covers_every_source_its_generator_vendors(self):
        self.assert_covers_every_source_vendored("regen_iam_tagging_api_actions", "iam-tagging-api-actions",
                                                 "fetch_tagging_api_permissions")

    def test_the_tagging_api_actions_check_covers_the_tables_its_generator_reads(self):
        """The generator keys on the request resources table, takes API Gateway's methods from the REST routes
        and each page's side from the authorized-actions table, and cross-checks the tag-on-create table, so a change
        to one of them selects its check."""
        for path in ("src/main/resources/aws/iam-request-resources.json", "src/main/resources/aws/rest-routes.json",
                     "src/main/resources/aws/iam-tag-on-create.json",
                     "src/main/resources/aws/iam-authorized-actions.json",
                     "tools/aws/regen_iam_authorized_actions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("iam-tagging-api-actions-verify", calls, path)

    def test_legacy_changed_argument_still_selects(self):
        result, calls = self.run_gate("CHANGED=  tools/aws/regen_service_namespaces.py  ")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["iam-namespaces-verify"], calls)

    def test_missing_file_fails_without_silently_skipping(self):
        result, calls = self.run_gate(f"CHANGED_FILE={self.directory / 'missing'}")
        self.assertNotEqual(0, result.returncode)
        self.assertCountEqual([], calls)

    def test_failed_check_does_not_hide_later_checks(self):
        result, calls = self.run_gate(self.changed_file(
            "tools/aws/regen_service_namespaces.py\ntools/aws/regen_iam_action_resources.py\n"
        ), fail_target="iam-namespaces-verify")
        self.assertNotEqual(0, result.returncode)
        # The S3 data event generator reads its read-only flags through the action resource generator it imports, and
        # the CloudTrail one through the S3 one.
        self.assertCountEqual(["iam-namespaces-verify", "iam-action-resources-verify",
                               "cloudtrail-s3-data-events-verify", "cloudtrail-read-only-operations-verify"], calls)
        self.assertIn("verification failed", result.stdout)
        self.assertNotIn("does not match upstream", result.stdout)
        self.assertIn("the service namespace list", result.stdout)

    def test_the_service_linked_role_recordings_check_covers_its_fetcher(self):
        for path in ("tools/slr/recordings.json", "tools/slr/service_linked_roles.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["slr-verify"], calls, path)

    def test_the_service_linked_role_docs_check_covers_its_fetcher_and_the_catalog_it_reads(self):
        """The fetcher keeps a policy its page names only when the managed policy catalog holds it."""
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/slr/docs.json", "tools/slr/fetch_slr_docs.py", "tools/slr/test_fetch_slr_docs.py",
                     "src/main/resources/iam/managed-policies.yaml", "tools/aws/regen_managed_policies.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["slr-docs-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_service_linked_role_refusals_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/iam/service-linked-role-refusals.json", "tools/aws/fetch_iam_slr_refusals.py",
                     "tools/aws/test_fetch_iam_slr_refusals.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            # The Lambda event source refusals and the S3 policy refusals are read with this fetcher's functions, and
            # the Identity Center guide's fetcher takes the code of the guide's error from these refusals.
            self.assertCountEqual(["slr-refusals-verify"]
                                  + (["lambda-source-refusals-verify", "s3-policy-refusals-verify"]
                                     if path.endswith("/fetch_iam_slr_refusals.py") else [])
                                  + (["identity-center-guide-verify"]
                                     if path.endswith("/service-linked-role-refusals.json") else []), calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)
        # The pin names the botocore whose IAM model gives each code its status, and is the source of the other
        # generators reading a model of it too.
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("tools/aws/requirements.txt\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("slr-refusals-verify", calls)
        self.assertIn("      - 'tools/aws/requirements.txt'\n", workflow)

    def test_the_lambda_source_refusals_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/lambda/event-source-refusals.json",
                     "tools/aws/fetch_lambda_source_refusals.py", "tools/aws/test_fetch_lambda_source_refusals.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["lambda-source-refusals-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_resource_policy_requirements_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/resource-policy-requirements.json",
                     "tools/aws/fetch_resource_policy_requirements.py",
                     "tools/aws/test_fetch_resource_policy_requirements.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["resource-policy-requirements-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)
        # A type is granted only where the request resources table gives it an ARN format.
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("src/main/resources/aws/iam-request-resources.json\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("resource-policy-requirements-verify", calls)

    def test_the_access_denied_messages_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/iam-access-denied-messages.json",
                     "tools/aws/fetch_iam_access_denied_messages.py",
                     "tools/aws/test_fetch_iam_access_denied_messages.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["iam-access-denied-messages-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_redshift_data_credentials_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/redshift-data-credentials.json",
                     "tools/aws/fetch_redshift_data_credentials.py",
                     "tools/aws/test_fetch_redshift_data_credentials.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(["redshift-data-credentials-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def assert_covers(self, target, *paths):
        """A change to each of `paths` runs the workflow, and of the checks `target` alone."""
        workflow = (Path(__file__).resolve().parents[2] / ".github/workflows/iam-data-drift.yml").read_text(
            encoding="utf-8")
        for path in paths:
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual([target], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_amazonmq_configurations_check_covers_its_fetcher(self):
        self.assert_covers("amazonmq-configurations-verify",
                           "src/main/resources/aws/amazonmq-configurations.json",
                           "tools/aws/fetch_amazonmq_configurations.py",
                           "tools/aws/test_fetch_amazonmq_configurations.py")

    def test_the_memorydb_parameters_check_covers_its_fetcher(self):
        self.assert_covers("memorydb-parameters-verify",
                           "src/main/resources/aws/memorydb-parameters.json",
                           "tools/aws/fetch_memorydb_parameters.py",
                           "tools/aws/test_fetch_memorydb_parameters.py")

    def test_the_control_catalog_check_covers_its_fetcher(self):
        self.assert_covers("control-catalog-verify",
                           "src/main/resources/aws/control-catalog.json",
                           "tools/aws/fetch_control_catalog.py",
                           "tools/aws/test_fetch_control_catalog.py")

    def test_the_flink_maintenance_windows_check_covers_its_fetcher(self):
        self.assert_covers("kinesisanalytics-maintenance-windows-verify",
                           "src/main/resources/aws/kinesisanalytics-maintenance-windows.json",
                           "tools/aws/fetch_kinesisanalytics_maintenance_windows.py",
                           "tools/aws/test_fetch_kinesisanalytics_maintenance_windows.py")

    def test_the_flink_maintenance_windows_check_covers_the_helpers_and_the_botocore_its_fetcher_reads(self):
        for path in ("tools/aws/fetch_sqs_redrive_permissions.py", "tools/aws/regen_partitions.py",
                     "tools/aws/requirements.txt"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("kinesisanalytics-maintenance-windows-verify", calls, path)

    def test_the_rds_sqlserver_options_check_covers_its_fetcher(self):
        self.assert_covers("rds-sqlserver-options-verify",
                           "src/main/resources/aws/rds-sqlserver-options.json",
                           "tools/aws/fetch_rds_sqlserver_options.py",
                           "tools/aws/test_fetch_rds_sqlserver_options.py")

    def test_the_iam_quotas_check_covers_its_fetcher(self):
        self.assert_covers("iam-quotas-verify",
                           "src/main/resources/aws/iam-quotas.json",
                           "tools/aws/fetch_iam_quotas.py",
                           "tools/aws/test_fetch_iam_quotas.py")

    def test_the_tag_policy_resource_types_check_covers_its_fetcher(self):
        self.assert_covers("tag-policy-resource-types-verify",
                           "src/main/resources/aws/tag-policy-resource-types.json",
                           "tools/aws/fetch_tag_policy_resource_types.py",
                           "tools/aws/test_fetch_tag_policy_resource_types.py")

    def test_the_redshift_role_trust_check_covers_its_files(self):
        self.assert_covers("redshift-role-trust-verify",
                           "src/main/resources/aws/redshift-role-trust.json",
                           "tools/aws/test_fetch_redshift_role_trust.py")

    def test_the_fetcher_reading_trust_policies_selects_both_checks_that_use_it(self):
        path = "tools/aws/fetch_redshift_role_trust.py"
        result, calls = self.run_gate(self.changed_file(path + "\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["redshift-role-trust-verify", "scheduler-role-trust-verify"], calls)
        workflow = (Path(__file__).resolve().parents[2] / ".github/workflows/iam-data-drift.yml").read_text(
            encoding="utf-8")
        self.assertIn(f"      - '{path}'\n", workflow)

    def test_the_full_aws_access_check_covers_its_fetcher(self):
        self.assert_covers("organizations-full-aws-access-verify",
                           "src/main/resources/aws/organizations-full-aws-access.json",
                           "tools/aws/fetch_organizations_full_aws_access.py",
                           "tools/aws/test_fetch_organizations_full_aws_access.py")

    def test_the_quota_refusals_check_covers_its_fetcher(self):
        self.assert_covers("iam-quota-refusals-verify",
                           "src/main/resources/aws/iam-quota-refusals.json",
                           "tools/aws/test_fetch_iam_quota_refusals.py")
        # The validation answers fetcher reads AWS's emulator through this fetcher's reader of its IAM crate.
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("tools/aws/fetch_iam_quota_refusals.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["iam-quota-refusals-verify", "iam-validation-answers-verify"], calls)

    def test_the_validation_answers_check_covers_its_fetcher_and_the_sts_shapes_reading_it(self):
        self.assert_covers("iam-validation-answers-verify",
                           "tools/aws/fetch_iam_validation_answers.py",
                           "tools/aws/test_fetch_iam_validation_answers.py")
        # STS's request shapes are generated from what the file vendors, through the readings of it.
        for path in ("src/main/resources/aws/iam-validation-answers.json", "tools/aws/validation_answers.py",
                     "tools/aws/test_validation_answers.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("sts-session-limits-verify", calls, path)
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("src/main/resources/aws/iam-validation-answers.json\n"))
        self.assertIn("iam-validation-answers-verify", calls)

    def test_the_scheduler_role_trust_check_covers_its_fetcher(self):
        self.assert_covers("scheduler-role-trust-verify",
                           "src/main/resources/aws/scheduler-role-trust.json",
                           "tools/aws/fetch_scheduler_role_trust.py",
                           "tools/aws/test_fetch_scheduler_role_trust.py")

    def test_the_delegation_owner_check_covers_its_fetcher(self):
        self.assert_covers("iam-delegation-owner-permissions-verify",
                           "src/main/resources/aws/iam-delegation-owner-permissions.json",
                           "tools/aws/fetch_iam_delegation_owner_permissions.py",
                           "tools/aws/test_fetch_iam_delegation_owner_permissions.py")

    def test_the_identity_center_guide_check_covers_its_fetcher(self):
        self.assert_covers("identity-center-guide-verify",
                           "src/main/resources/aws/identity-center-guide.json",
                           "tools/aws/fetch_identity_center_guide.py",
                           "tools/aws/test_fetch_identity_center_guide.py")

    def test_the_sam_policies_check_covers_its_fetcher(self):
        self.assert_covers("sam-policies-verify",
                           "src/main/resources/aws/sam-policies.json",
                           "tools/aws/fetch_sam_policies.py",
                           "tools/aws/test_fetch_sam_policies.py")

    def test_the_role_trust_policies_check_covers_its_files(self):
        self.assert_covers("role-trust-policies-verify",
                           "src/main/resources/aws/role-trust-policies.json",
                           "tools/aws/sources/role-trust-policies.json",
                           "tools/aws/fetch_role_trust_policies.py",
                           "tools/aws/test_fetch_role_trust_policies.py",
                           "tools/aws/regen_role_trust_policies.py",
                           "tools/aws/test_regen_role_trust_policies.py")

    def test_the_codebuild_sharing_actions_check_covers_its_fetcher(self):
        self.assert_covers("codebuild-sharing-actions-verify",
                           "src/main/resources/aws/codebuild-sharing-actions.json",
                           "tools/aws/fetch_codebuild_sharing_actions.py",
                           "tools/aws/test_fetch_codebuild_sharing_actions.py")

    def test_the_s3_policy_refusals_check_covers_its_fetcher(self):
        self.assert_covers("s3-policy-refusals-verify",
                           "src/main/resources/aws/s3-policy-refusals.json",
                           "tools/aws/fetch_s3_policy_refusals.py",
                           "tools/aws/test_fetch_s3_policy_refusals.py")

    def test_the_sts_policy_arn_answers_check_covers_its_fetcher(self):
        self.assert_covers("sts-policy-arn-answers-verify",
                           "src/main/resources/aws/sts-policy-arn-answers.json",
                           "tools/aws/test_fetch_sts_policy_arn_answers.py")
        # The principal refusals fetcher reads the suite's checks through this fetcher's reader.
        self.calls.unlink(missing_ok=True)
        result, calls = self.run_gate(self.changed_file("tools/aws/fetch_sts_policy_arn_answers.py\n"))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertCountEqual(["iam-principal-refusals-verify", "sts-policy-arn-answers-verify"], calls)

    def test_the_sts_policy_arn_answers_check_covers_the_tables_its_fetcher_places_answers_by(self):
        for path in ("src/main/resources/aws/sts-request-shapes.json", "src/main/resources/aws/iam-request-shapes.json",
                     "src/main/resources/aws/iam-request-resources.json", "tools/aws/requirements.txt",
                     "tools/aws/fetch_access_denied_forms.py", "tools/aws/regen_iam_request_resources.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("sts-policy-arn-answers-verify", calls, path)

    def test_the_dynamodb_stream_view_type_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/dynamodb-stream-view-type.json",
                     "tools/aws/fetch_dynamodb_stream_view_type.py",
                     "tools/aws/test_fetch_dynamodb_stream_view_type.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(["dynamodb-stream-view-type-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_dynamodb_throttling_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/dynamodb-throttling.json",
                     "tools/aws/fetch_dynamodb_throttling.py",
                     "tools/aws/test_fetch_dynamodb_throttling.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(["dynamodb-throttling-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_iam_principal_types_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/iam-principal-types.json",
                     "tools/aws/sources/iam-principal-types.json",
                     "tools/aws/fetch_iam_principal_types.py",
                     "tools/aws/test_fetch_iam_principal_types.py",
                     "tools/aws/regen_iam_principal_types.py",
                     "tools/aws/test_regen_iam_principal_types.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            # The principal refusals fetcher reads the grammar's statement and principal blocks from the source.
            expected = (["iam-principal-refusals-verify", "iam-principal-types-verify"]
                        if path == "tools/aws/sources/iam-principal-types.json" else ["iam-principal-types-verify"])
            self.assertCountEqual(expected, calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_iam_access_denied_forms_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("src/main/resources/aws/iam-access-denied-forms.json",
                     "tools/aws/sources/access-denied-forms.json",
                     "tools/aws/fetch_access_denied_forms.py",
                     "tools/aws/test_fetch_access_denied_forms.py",
                     "tools/aws/regen_iam_access_denied_forms.py",
                     "tools/aws/test_regen_iam_access_denied_forms.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            if path == "tools/aws/fetch_access_denied_forms.py":
                # The EventBridge dead-letter codes fetcher reads the suite through it.
                self.assertIn("iam-access-denied-forms-verify", calls, path)
                self.assertIn("iam-authorized-actions-verify", calls, path)
            else:
                self.assertEqual(["iam-access-denied-forms-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_stepfunctions_sdk_integrations_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/stepfunctions-sdk-integrations.json",
                     "tools/aws/fetch_stepfunctions_sdk_integrations.py",
                     "tools/aws/test_fetch_stepfunctions_sdk_integrations.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["stepfunctions-sdk-integrations-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_scheduler_templated_targets_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/scheduler-templated-targets.json",
                     "tools/aws/fetch_scheduler_templated_targets.py",
                     "tools/aws/test_fetch_scheduler_templated_targets.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertCountEqual(["scheduler-templated-targets-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_service_authorization_tagging_check_covers_its_fetcher_and_the_table_read_from_it(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/service-authorization-tagging-actions.json",
                     "tools/aws/fetch_service_authorization_tagging.py",
                     "tools/aws/test_fetch_service_authorization_tagging.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            # The exceptions fetcher reads a description with this fetcher's reader, so a change to it is one to both.
            fetcher = path == "tools/aws/fetch_service_authorization_tagging.py"
            importers = ["tagging-api-exceptions-verify"] if fetcher else []
            self.assertCountEqual(["iam-tagging-api-actions-verify", "service-authorization-tagging-verify", *importers],
                             calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_tagging_api_exceptions_check_covers_its_fetcher_and_the_table_read_from_it(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/tagging-api-exceptions.json",
                     "tools/aws/fetch_tagging_api_exceptions.py",
                     "tools/aws/test_fetch_tagging_api_exceptions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            # The descriptions fetcher reads the file for the actions a type also needs, whose request keys it holds.
            readers = ["service-authorization-tagging-verify"] if path.endswith(".json") else []
            self.assertCountEqual(["iam-tagging-api-actions-verify", *readers, "tagging-api-exceptions-verify"], calls,
                             path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_lambda_cross_account_check_covers_its_fetcher_and_the_table_read_from_it(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/lambda-cross-account-actions.json",
                     "tools/aws/fetch_lambda_cross_account_actions.py",
                     "tools/aws/test_fetch_lambda_cross_account_actions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            own = ["iam-request-resources-verify", "lambda-cross-account-actions-verify"]
            if path == "tools/aws/fetch_lambda_cross_account_actions.py":
                # The generators that read the table's module import the fetcher through it.
                self.assertLessEqual({*own, "iam-authorized-actions-verify"}, set(calls))
            else:
                self.assertCountEqual(own, calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)

    def test_the_scheduler_unsupported_actions_check_covers_its_fetcher(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/iam-data-drift.yml").read_text(encoding="utf-8")
        for path in ("tools/aws/sources/scheduler-unsupported-actions.json",
                     "tools/aws/fetch_scheduler_unsupported_actions.py",
                     "tools/aws/test_fetch_scheduler_unsupported_actions.py"):
            self.calls.unlink(missing_ok=True)
            result, calls = self.run_gate(self.changed_file(path + "\n"))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(["scheduler-unsupported-actions-verify"], calls, path)
            self.assertIn(f"      - '{path}'\n", workflow, path)


ROOT = Path(__file__).resolve().parents[2]


class IamDataVerifyManifestTest(unittest.TestCase):
    def run_gate(self, contents=None, legacy=None, missing=False, fail_target=""):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            calls = root / "calls"
            stub = root / "verify.py"
            stub.write_text(
                "import os, pathlib, sys\n"
                "with pathlib.Path(os.environ['VERIFY_CALLS']).open('a') as f: "
                "f.write(sys.argv[-1] + '\\n')\n"
                "sys.exit(1 if sys.argv[-1] == os.environ['FAIL_TARGET'] else 0)\n"
            )
            command = ["make", "--no-print-directory", "iam-data-verify",
                       "MAKE=python3 " + str(stub)]
            if contents is not None or missing:
                manifest = root / "changed paths.txt"
                if not missing:
                    manifest.write_text(contents)
                command.append("CHANGED_FILE=" + str(manifest))
            if legacy is not None:
                command.append("CHANGED=" + legacy)
            environment = dict(os.environ, VERIFY_CALLS=str(calls), FAIL_TARGET=fail_target)
            result = subprocess.run(command, cwd=ROOT, env=environment,
                                    capture_output=True, text=True, timeout=30)
            return result, calls.read_text().splitlines() if calls.exists() else []

    def test_large_manifest_selects_only_covered_verifiers(self):
        paths = "".join(f"src/main/java/unrelated/package/Service{index}.java\n"
                        for index in range(12000))
        result, calls = self.run_gate(paths + "src/main/resources/aws/iam-service-namespaces.json\n")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertCountEqual(["iam-namespaces-verify", "iam-passed-roles-verify", "iam-tag-on-create-verify",
                               "iam-request-resources-verify", "iam-global-condition-keys-verify"], calls)

    def test_empty_manifest_and_default_run_every_verifier(self):
        default, expected = self.run_gate()
        empty, actual = self.run_gate("")
        blank, blank_calls = self.run_gate("\n  \n")
        self.assertEqual(0, blank.returncode, blank.stdout)
        self.assertCountEqual(expected, blank_calls)
        self.assertEqual(0, default.returncode, default.stdout)
        self.assertEqual(0, empty.returncode, empty.stdout)
        self.assertEqual(73, len(expected))
        self.assertIn("scheduler-templated-targets-verify", expected)
        self.assertIn("aps-quotas-verify", expected)
        self.assertIn("aps-prometheus-apis-verify", expected)
        self.assertIn("iam-tagging-api-actions-verify", expected)
        self.assertIn("slr-verify", expected)
        self.assertIn("cloudtrail-s3-data-events-verify", expected)
        self.assertIn("documented-routes-verify", expected)
        self.assertCountEqual(expected, actual)

    def test_missing_manifest_fails_before_skipping_checks(self):
        result, calls = self.run_gate(missing=True)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("cannot read changed-file manifest", result.stdout)
        self.assertCountEqual([], calls)

    def test_unrelated_paths_do_not_run_verifiers(self):
        result, calls = self.run_gate("docs/example.md\n")
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertCountEqual([], calls)

    def test_legacy_list_and_manifest_select_the_same_checks(self):
        paths = ["src/main/resources/aws/iam-service-namespaces.json",
                 "src/main/resources/aws/iam-action-resources.json"]
        legacy, expected = self.run_gate(legacy=" ".join(paths))
        manifest, actual = self.run_gate("\n".join(paths))
        self.assertEqual(0, legacy.returncode, legacy.stdout)
        self.assertEqual(0, manifest.returncode, manifest.stdout)
        self.assertCountEqual(["iam-namespaces-verify", "iam-action-resources-verify", "iam-passed-roles-verify",
                               "iam-tag-on-create-verify", "iam-request-resources-verify",
                               "iam-global-condition-keys-verify"], expected)
        self.assertCountEqual(expected, actual)

    def test_failure_does_not_hide_later_verifier_results(self):
        result, calls = self.run_gate("", fail_target="iam-namespaces-verify")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(73, len(calls))
        self.assertIn("aps-quotas-verify", calls)
        self.assertIn("aps-prometheus-apis-verify", calls)
        self.assertIn("slr-verify", calls)
        self.assertIn("cloudtrail-s3-data-events-verify", calls)
        self.assertIn("documented-routes-verify", calls)
        self.assertIn("the service namespace list, see its message above", result.stdout)


RUNNER = Path(__file__).resolve().parent / "run_iam_checks.py"

STUB = """import os, pathlib, sys, time
target = sys.argv[-1]
directory = pathlib.Path(os.environ["CHECK_DIR"])
(directory / ("started-" + target)).touch()
if target == os.environ["SLOW_TARGET"]:
    time.sleep(0.5)
minimum = int(os.environ["MIN_STARTED"])
deadline = time.monotonic() + 10
while len(list(directory.glob("started-*"))) < minimum and time.monotonic() < deadline:
    time.sleep(0.05)
if len(list(directory.glob("started-*"))) < minimum:
    print("did not run beside " + str(minimum) + " others")
    sys.exit(1)
print("ran " + target)
sys.exit(1 if target == os.environ["FAIL_TARGET"] else 0)
"""


class IamChecksRunnerTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.stub = self.directory / "stub.py"
        self.stub.write_text(STUB)

    def run_checks(self, checks, fail_target="", slow_target="", at_once=0, jobs=None):
        checks_file = self.directory / "checks.txt"
        checks_file.write_text("".join(f"{target}\t{description}\n" for target, description in checks))
        command = [sys.executable, str(RUNNER), "--make", f"{sys.executable} {self.stub}",
                   "--checks", str(checks_file)]
        if jobs is not None:
            command += ["--jobs", str(jobs)]
        environment = dict(os.environ, CHECK_DIR=str(self.directory), FAIL_TARGET=fail_target,
                           SLOW_TARGET=slow_target, MIN_STARTED=str(at_once))
        result = subprocess.run(command, capture_output=True, text=True, env=environment, timeout=120)
        return result, checks_file.exists()

    def test_every_check_runs_is_printed_in_order_and_each_failure_is_named(self):
        checks = [("slow-check", "the slow check"), ("fast-check", "the fast check"),
                  ("broken-check", "the broken check")]
        result, left_behind = self.run_checks(checks, fail_target="broken-check", slow_target="slow-check")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(3, len(list(self.directory.glob("started-*"))))
        # The fast check finishes first; its output still follows the slow one's, as the checks were selected.
        self.assertLess(result.stdout.index("== the slow check"), result.stdout.index("== the fast check"))
        self.assertIn("the broken check, see its message above", result.stdout)
        self.assertNotIn("the fast check, see its message above", result.stdout)
        self.assertFalse(left_behind)

    def test_passing_checks_name_nothing_and_leave_no_file(self):
        result, left_behind = self.run_checks([("check-a", "check a"), ("check-b", "check b")])
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertNotIn("see its message above", result.stdout)
        self.assertFalse(left_behind)

    def test_four_checks_run_at_the_same_time(self):
        checks = [(f"check-{index}", f"check {index}") for index in range(4)]
        result, _ = self.run_checks(checks, at_once=4)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
