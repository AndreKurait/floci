package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Integration;
import software.amazon.awssdk.services.rds.model.IntegrationNotFoundException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::RDS::Integration}: made between a cluster and a namespace, updated in place, replaced and undone. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsIntegrationIntegrationTest {

    private static final String CREATED = """
            "DataFilter": "include: orders.*.*", "Tags": [{"Key": "env", "Value": "dev"}]""";
    private static final String CHANGED = """
            "IntegrationName": {"Fn::Sub": "${AWS::StackName}-renamed"}, "DataFilter": "include: sales.*.*",
            "Description": "sales into Redshift", "Tags": [{"Key": "env", "Value": "prod"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-zetl");

    @Test
    void theIntegrationIsRenamedInPlaceAndReplacedForAnotherSource() {
        Stack created = stack.create(template("First", CREATED, ""));
        String arn = output(created, "Ref");
        Integration integration = integration(arn);
        assertEquals(output(created, "Arn"), integration.integrationArn());
        assertEquals(output(created, "First"), integration.sourceArn());
        assertEquals(output(created, "Target"), integration.targetArn());
        assertTrue(integration.integrationName().startsWith(stack.name()), integration.integrationName());
        rds().addTagsToResource(request -> request.resourceName(arn)
                .tags(Tag.builder().key("owner").value("ops").build()));

        Stack changed = stack.update(template("First", CHANGED, ""), "UPDATE_COMPLETE");
        assertEquals(arn, output(changed, "Ref"));
        assertEquals("-renamed include: sales.*.* sales into Redshift", settings(arn));
        assertEquals(Map.of("env", "prod", "owner", "ops"), tags(arn));

        Stack moved = stack.update(template("Second", CHANGED.replace("-renamed", "-moved"), ""), "UPDATE_COMPLETE");
        String replacement = output(moved, "Ref");
        assertNotEquals(arn, replacement);
        assertEquals(output(created, "Second"), integration(replacement).sourceArn());
        assertThrows(IntegrationNotFoundException.class, () -> integration(arn));
    }

    @Test
    void aFailedUpdatePutsTheIntegrationBack() {
        Stack created = stack.create(template("First", CREATED, ""));
        String arn = output(created, "Ref");
        Integration before = integration(arn);
        String failing = CfnStackWaits.failingResourceAfter("Zero");

        for (String source : List.of("First", "Second")) {
            Stack rolledBack = stack.update(template(source, CHANGED, failing), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(arn, output(rolledBack, "Ref"));
            assertEquals(before, integration(arn));
        }
        assertEquals(List.of(arn), rds().describeIntegrations(request -> { }).integrations().stream()
                .filter(integration -> integration.targetArn().equals(before.targetArn()))
                .map(Integration::integrationArn).toList());
    }

    private String template(String source, String properties, String more) {
        String cluster = """
                {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "correct-horse-1"}}""";
        return """
                {"Resources": {
                  "First": %1$s, "Second": %1$s,
                  "Target": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {"NamespaceName": "%2$s"}},
                  "Zero": {"Type": "AWS::RDS::Integration", "Properties": {
                    "SourceArn": {"Fn::GetAtt": ["%3$s", "DBClusterArn"]},
                    "TargetArn": {"Fn::GetAtt": ["Target", "Namespace.NamespaceArn"]}, %4$s}}%5$s},
                 "Outputs": {"Ref": {"Value": {"Ref": "Zero"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Zero", "IntegrationArn"]}},
                   "First": {"Value": {"Fn::GetAtt": ["First", "DBClusterArn"]}},
                   "Second": {"Value": {"Fn::GetAtt": ["Second", "DBClusterArn"]}},
                   "Target": {"Value": {"Fn::GetAtt": ["Target", "Namespace.NamespaceArn"]}}}}"""
                .formatted(cluster, stack.name(), source, properties, more);
    }

    // The tags in the order of their keys: the order they are reported in says nothing.
    private Integration integration(String arn) {
        Integration found = rds().describeIntegrations(request -> request.integrationIdentifier(arn)).integrations()
                .getFirst();
        return found.toBuilder().tags(found.tags().stream().sorted(Comparator.comparing(Tag::key)).toList()).build();
    }

    private String settings(String arn) {
        Integration integration = integration(arn);
        return integration.integrationName().substring(stack.name().length()) + " " + integration.dataFilter() + " "
                + integration.description();
    }

    private Map<String, String> tags(String arn) {
        return rds().listTagsForResource(request -> request.resourceName(arn)).tagList().stream()
                .filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
