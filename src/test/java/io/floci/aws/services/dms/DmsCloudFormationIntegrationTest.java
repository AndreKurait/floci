package io.floci.aws.services.dms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dms.model.DmsResource;
import io.floci.aws.services.dms.model.ReplicationSubnetGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.DmsTestCertificate;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::DMS} types, on the subnets of the default VPC. */
@QuarkusTest
class DmsCloudFormationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String MAPPINGS = """
            {"rules": [{"rule-type": "selection", "rule-id": "1", "rule-name": "1", "rule-action": "include",
              "object-locator": {"schema-name": "app", "table-name": "%s"}}]}""";

    @Inject
    DmsService dms;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-dms");

    @Test
    void aMigrationChangesInPlaceAndRollsBack() {
        Stack created = stack.create(migration("one", ""));
        String name = stack.name();
        assertEquals(name + "-group", output(created, "Group"));
        for (String type : List.of("Instance", "Source", "Target", "Task", "Config", "Certificate")) {
            assertThat(output(created, type), startsWith("arn:aws:dms:us-east-1:000000000000:"));
            assertEquals(output(created, type), output(created, type + "Arn"));
        }
        assertThat(attributes(created, "Target").path("EndpointIdentifier").asString(), startsWith(name + "-Target-"));
        assertEquals("role", attributes(created, "Target").path("KafkaSettings").path("SaslUsername").asString());
        assertEquals(output(created, "Certificate"),
                attributes(created, "Source").path("CertificateArn").asString());
        assertHas(created, "one", 1, "require");

        stack.update(migration("two", CfnStackWaits.failingResourceAfter("Config")), "UPDATE_ROLLBACK_COMPLETE");
        assertHas(created, "one", 1, "require");

        Stack updated = stack.update(migration("two", ""), "UPDATE_COMPLETE");
        for (String type : List.of("Group", "Instance", "Source", "Target", "Task", "Config", "Certificate")) {
            assertEquals(output(created, type), output(updated, type));
        }
        assertHas(created, "two", 2, "none");

        CfnStackWaits.deleteStack(name);
        for (String type : List.of("Instance", "Source", "Target", "Task", "Config", "Certificate")) {
            assertThrows(AwsException.class, () -> attributes(created, type));
        }
        assertTrue(dms.findReplicationSubnetGroup(REGION, name + "-group").isEmpty());
    }

    @Test
    void aRunningTaskTakesOnlyTags() {
        Stack created = stack.create(task("one", "orders"));
        String arn = output(created, "Task");
        dms.startReplicationTask(mapper.createObjectNode().put("ReplicationTaskArn", arn)
                .put("StartReplicationTaskType", "start-replication"), REGION);

        stack.update(task("two", "orders"), "UPDATE_COMPLETE");
        assertEquals(Map.of("Step", "two"), StackTags.others(dms.storedTags(arn)));
        assertEquals("running", attributes(created, "Task").path("Status").asString());

        stack.update(task("three", "customers"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("Stop it first"));
        assertEquals(Map.of("Step", "two"), StackTags.others(dms.storedTags(arn)));
        assertThat(attributes(created, "Task").path("TableMappings").asString(), containsString("orders"));

        dms.stopReplicationTask(mapper.createObjectNode().put("ReplicationTaskArn", arn), REGION);
        stack.update(task("three", "customers"), "UPDATE_COMPLETE");
        assertThat(attributes(created, "Task").path("TableMappings").asString(), containsString("customers"));
        assertEquals("stopped", attributes(created, "Task").path("Status").asString());
    }

    /** An identifier takes no two hyphens in a row, which a stack's name may have, also where it is cut. */
    @ParameterizedTest
    @ValueSource(strings = {"dms-stack-of-a-long-name-that-is-cut", "dms--stack"})
    void aGeneratedIdentifierHasNoTwoHyphensInARow(String name) {
        Stack created = CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), name, """
                {"Resources": {
                  "GroupOfTheWholeMigration": {"Type": "AWS::DMS::ReplicationSubnetGroup", "Properties": {
                    "ReplicationSubnetGroupDescription": "group", "SubnetIds": ["%s", "%s"]}},
                  "InstanceOfTheWholeMigration": {"Type": "AWS::DMS::ReplicationInstance", "Properties": {
                    "ReplicationInstanceClass": "dms.t3.micro",
                    "ReplicationSubnetGroupIdentifier": {"Ref": "GroupOfTheWholeMigration"}}}},
                 "Outputs": {"Instance": {"Value": {"Ref": "InstanceOfTheWholeMigration"}}}}"""
                .formatted(subnet("a"), subnet("b")), "CREATE_COMPLETE");
        String identifier = attributes(created, "Instance").path("ReplicationInstanceIdentifier").asString();
        assertThat(identifier, startsWith("dms-stack"));
        assertThat(identifier, containsString("-instanceofthewholemigrat"));
        CfnStackWaits.deleteStack(name);
    }

    @Test
    void anIdentifierInUseIsRefused() {
        stack.create(task("one", "orders"));
        String other = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), other, """
                {"Resources": {"Source": {"Type": "AWS::DMS::Endpoint", "Properties": {
                  "EndpointIdentifier": "%s", "EndpointType": "source", "EngineName": "mysql"}}}}"""
                .formatted(stack.name()), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(other), containsString("already exists"));
        CfnStackWaits.deleteStack(other);
        assertFalse(dms.storedArn("Endpoint", stack.name(), REGION).isEmpty());
    }

    private void assertHas(Stack created, String step, int number, String sslMode) {
        String name = stack.name() + "-" + step;
        ReplicationSubnetGroup group = dms.findReplicationSubnetGroup(REGION, output(created, "Group")).orElseThrow();
        assertEquals(step, group.getReplicationSubnetGroupDescription());
        assertEquals(List.of(subnet("a"), subnet(zone(step))), group.getSubnetIds());

        JsonNode instance = attributes(created, "Instance");
        assertEquals(name, instance.path("ReplicationInstanceIdentifier").asString());
        assertEquals(50 + number, instance.path("AllocatedStorage").asInt());
        assertEquals(number == 2, instance.path("AutoMinorVersionUpgrade").asBoolean());
        assertFalse(instance.path("PubliclyAccessible").asBoolean());

        DmsResource source = dms.describeByArn(output(created, "Source"), REGION);
        assertEquals(name, source.getAttributes().path("EndpointIdentifier").asString());
        assertEquals(sslMode, source.getAttributes().path("SslMode").asString());
        assertEquals(number, source.getAttributes().path("MySQLSettings").path("EventsPollInterval").asInt());
        assertEquals("password-" + step, source.getPassword());

        JsonNode task = attributes(created, "Task");
        assertEquals(name, task.path("ReplicationTaskIdentifier").asString());
        assertEquals(MAPPINGS.formatted(step), task.path("TableMappings").asString());
        assertEquals("ready", task.path("Status").asString());

        JsonNode config = attributes(created, "Config");
        assertEquals(name, config.path("ReplicationConfigIdentifier").asString());
        assertEquals(2 * number, config.path("ComputeConfig").path("MaxCapacityUnits").asInt());
        assertEquals(mapper.readTree(MAPPINGS.formatted(step)),
                mapper.readTree(config.path("TableMappings").asString()));

        for (String type : List.of("Instance", "Source", "Task", "Config")) {
            assertEquals(Map.of("Step", step), StackTags.others(dms.storedTags(output(created, type))));
        }
        assertEquals(Map.of("Step", step), StackTags.others(dms.storedTags("arn:aws:dms:us-east-1:000000000000:subgrp:"
                + output(created, "Group"))));
    }

    private JsonNode attributes(Stack created, String output) {
        return dms.describeByArn(output(created, output), REGION).getAttributes();
    }

    private static String subnet(String zone) {
        return Ec2Service.defaultSubnetId(REGION, zone, "000000000000");
    }

    private static String zone(String step) {
        return "one".equals(step) ? "b" : "c";
    }

    private String migration(String step, String more) {
        int number = "one".equals(step) ? 1 : 2;
        String changed = "one".equals(step) ? "\"SslMode\": \"require\", " : "";
        String minor = "one".equals(step) ? "\"AutoMinorVersionUpgrade\": false, " : "";
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::DMS::ReplicationSubnetGroup", "Properties": {
                    "ReplicationSubnetGroupIdentifier": "%1$s-Group", "ReplicationSubnetGroupDescription": "%2$s",
                    "SubnetIds": ["%3$s", "%4$s"], "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Instance": {"Type": "AWS::DMS::ReplicationInstance", "Properties": {
                    "ReplicationInstanceIdentifier": "%1$s-%2$s", "ReplicationInstanceClass": "dms.t3.micro",
                    "AllocatedStorage": "5%5$d", %7$s"PubliclyAccessible": false,
                    "ReplicationSubnetGroupIdentifier": {"Ref": "Group"}, "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Certificate": {"Type": "AWS::DMS::Certificate", "Properties": {"CertificatePem": %8$s}},
                  "Source": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointIdentifier": "%1$s-%2$s",
                    "EndpointType": "source", "EngineName": "mysql", "ServerName": "db.example.com", "Port": 3306,
                    "Username": "app", "Password": "password-%2$s", %6$s"CertificateArn": {"Ref": "Certificate"},
                    "MySqlSettings": {"EventsPollInterval": %5$d}, "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Target": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointType": "target",
                    "EngineName": "kafka", "KafkaSettings": {"Broker": "b:9092", "SaslUserName": "role"}}},
                  "Task": {"Type": "AWS::DMS::ReplicationTask", "Properties": {
                    "ReplicationTaskIdentifier": "%1$s-%2$s", "MigrationType": "full-load",
                    "ReplicationInstanceArn": {"Ref": "Instance"}, "SourceEndpointArn": {"Ref": "Source"},
                    "TargetEndpointArn": {"Ref": "Target"}, "TableMappings": %9$s,
                    "Tags": [{"Key": "Step", "Value": "%2$s"}]}},
                  "Config": {"Type": "AWS::DMS::ReplicationConfig", "DependsOn": "Task", "Properties": {
                    "ReplicationConfigIdentifier": "%1$s-%2$s", "ReplicationType": "full-load",
                    "SourceEndpointArn": {"Ref": "Source"}, "TargetEndpointArn": {"Ref": "Target"},
                    "ComputeConfig": {"MaxCapacityUnits": %10$d, "ReplicationSubnetGroupId": {"Ref": "Group"}},
                    "TableMappings": %11$s, "Tags": [{"Key": "Step", "Value": "%2$s"}]}}%12$s},
                 "Outputs": {"Group": {"Value": {"Ref": "Group"}},
                  "Instance": {"Value": {"Ref": "Instance"}}, "Source": {"Value": {"Ref": "Source"}},
                  "Target": {"Value": {"Ref": "Target"}}, "Task": {"Value": {"Ref": "Task"}},
                  "Config": {"Value": {"Ref": "Config"}}, "Certificate": {"Value": {"Ref": "Certificate"}},
                  "InstanceArn": {"Value": {"Fn::GetAtt": ["Instance", "ReplicationInstanceArn"]}},
                  "SourceArn": {"Value": {"Fn::GetAtt": ["Source", "EndpointArn"]}},
                  "TargetArn": {"Value": {"Fn::GetAtt": ["Target", "EndpointArn"]}},
                  "TaskArn": {"Value": {"Fn::GetAtt": ["Task", "ReplicationTaskArn"]}},
                  "ConfigArn": {"Value": {"Fn::GetAtt": ["Config", "ReplicationConfigArn"]}},
                  "CertificateArn": {"Value": {"Fn::GetAtt": ["Certificate", "CertificateArn"]}},
                  "Address": {"Value": {"Fn::Sub": "ip:${Instance.ReplicationInstancePrivateIpAddresses}"}}}}"""
                .formatted(stack.name(), step, subnet("a"), subnet(zone(step)), number, changed, minor,
                        json(DmsTestCertificate.PEM), json(MAPPINGS.formatted(step)), 2 * number,
                        MAPPINGS.formatted(step), more);
    }

    private String task(String step, String table) {
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::DMS::ReplicationSubnetGroup", "Properties": {
                    "ReplicationSubnetGroupDescription": "group", "SubnetIds": ["%s", "%s"]}},
                  "Instance": {"Type": "AWS::DMS::ReplicationInstance", "Properties": {
                    "ReplicationInstanceClass": "dms.t3.micro",
                    "ReplicationSubnetGroupIdentifier": {"Ref": "Group"}}},
                  "Source": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointIdentifier": "%s",
                    "EndpointType": "source", "EngineName": "mysql"}},
                  "Target": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointType": "target",
                    "EngineName": "s3", "S3Settings": {"BucketName": "target"}}},
                  "Task": {"Type": "AWS::DMS::ReplicationTask", "Properties": {"MigrationType": "full-load",
                    "ReplicationInstanceArn": {"Ref": "Instance"}, "SourceEndpointArn": {"Ref": "Source"},
                    "TargetEndpointArn": {"Ref": "Target"}, "TableMappings": %s,
                    "Tags": [{"Key": "Step", "Value": "%s"}]}}},
                 "Outputs": {"Task": {"Value": {"Ref": "Task"}}}}"""
                .formatted(subnet("a"), subnet("b"), stack.name(), json(MAPPINGS.formatted(table)), step);
    }

    private String json(String text) {
        return mapper.writeValueAsString(text);
    }
}
