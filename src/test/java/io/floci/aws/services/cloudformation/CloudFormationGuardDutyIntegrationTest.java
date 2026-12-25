package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A detector, its member and its publishing destination of a stack, in accounts that have no other detector. */
@QuarkusTest
class CloudFormationGuardDutyIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-guardduty");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theDetectorAndWhatHangsOnItFollowTheTemplate() {
        String account = "471200000001";
        CloudFormationClient stacks = client(account);
        String features = """
                "Features": [{"Name": "S3_DATA_EVENTS", "Status": "ENABLED"}]""";
        Stack created = CfnStackWaits.createStack(stacks, stack.name(), monitored("true", features, "old", ""),
                "CREATE_COMPLETE");
        String detector = output(created, "Detector");
        String destination = output(created, "Destination");
        assertEquals("222222222222", output(created, "Member"));
        assertEquals("PUBLISHING", output(created, "Status"));
        assertDetector(account, detector, "ENABLED", "old", Map.of("S3_DATA_EVENTS", "ENABLED"));
        assertMember(account, detector, "old", "Created");
        assertDestination(account, detector, destination, "old");

        String more = """
                "Features": [{"Name": "RUNTIME_MONITORING", "Status": "ENABLED", "AdditionalConfiguration": [
                  {"Name": "EC2_AGENT_MANAGEMENT", "Status": "ENABLED"}]}]""";
        CfnStackWaits.updateStack(stacks, stack.name(), monitored("false", more, "new",
                CfnStackWaits.failingResourceAfter("Destination")), "UPDATE_ROLLBACK_COMPLETE");
        assertDetector(account, detector, "ENABLED", "old", Map.of("S3_DATA_EVENTS", "ENABLED"));
        assertMember(account, detector, "old", "Created");
        assertDestination(account, detector, destination, "old");

        CfnStackWaits.updateStack(stacks, stack.name(), monitored("false", more, "new", ""), "UPDATE_COMPLETE");
        assertDetector(account, detector, "DISABLED", "new",
                Map.of("S3_DATA_EVENTS", "ENABLED", "RUNTIME_MONITORING", "ENABLED"));
        assertMember(account, detector, "new", "Invited");
        assertDestination(account, detector, destination, "new");

        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stacks, second, """
                {"Resources": {"Detector": {"Type": "AWS::GuardDuty::Detector", "Properties": {"Enable": true}}}}""",
                "ROLLBACK_COMPLETE");
        assertTrue(stacks.describeStackEvents(request -> request.stackName(second)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason)
                .anyMatch(reason -> reason != null && reason.contains("a detector already exists")));
        CfnStackWaits.deleteStack(stacks, second);

        CfnStackWaits.deleteStack(stacks, stack.name());
        assertEquals(List.of(), get(account, "/detector").getList("detectorIds"));
    }

    @Test
    void dataSourcesTurnOnTheFeaturesThatReplacedThem() {
        String account = "471200000002";
        CloudFormationClient stacks = client(account);
        String sources = """
                "DataSources": {"S3Logs": {"Enable": true}, "Kubernetes": {"AuditLogs": {"Enable": false}},
                  "MalwareProtection": {"ScanEc2InstanceWithFindings": {"EbsVolumes": true}}}""";
        String template = """
                {"Resources": {"Detector": {"Type": "AWS::GuardDuty::Detector", "Properties": {
                  "Enable": true, %s}}}, "Outputs": {"Detector": {"Value": {"Ref": "Detector"}}}}""";
        Stack created = CfnStackWaits.createStack(stacks, stack.name(), template.formatted(sources),
                "CREATE_COMPLETE");
        assertEquals(Map.of("S3_DATA_EVENTS", "ENABLED", "EKS_AUDIT_LOGS", "DISABLED", "EBS_MALWARE_PROTECTION",
                "ENABLED"), features(get(account, "/detector/" + output(created, "Detector"))));
        CfnStackWaits.updateStack(stacks, stack.name(), template.formatted(sources
                + ", \"Features\": [{\"Name\": \"S3_DATA_EVENTS\", \"Status\": \"ENABLED\"}]"),
                "UPDATE_ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stacks, stack.name());
    }

    private static String monitored(String enabled, String features, String stage, String more) {
        return """
                {"Resources": {
                  "Detector": {"Type": "AWS::GuardDuty::Detector", "Properties": {"Enable": %1$s, %2$s,
                    "FindingPublishingFrequency": "%3$s",
                    "Tags": [{"Key": "stage", "Value": "%4$s"}, {"Key": "kept", "Value": "1"}]}},
                  "Member": {"Type": "AWS::GuardDuty::Member", "Properties": {"DetectorId": {"Ref": "Detector"},
                    "MemberId": "222222222222", "Email": "%4$s@example.com"%5$s}},
                  "Destination": {"DependsOn": "Member", "Type": "AWS::GuardDuty::PublishingDestination",
                   "Properties": {
                    "DetectorId": {"Ref": "Detector"}, "DestinationType": "S3", "DestinationProperties": {
                      "DestinationArn": "arn:aws:s3:::%4$s", "KmsKeyArn": "%4$s-key"},
                    "Tags": [{"Key": "stage", "Value": "%4$s"}, {"Key": "kept", "Value": "1"}]}}%6$s},
                 "Outputs": {
                  "Detector": {"Value": {"Ref": "Detector"}}, "Member": {"Value": {"Ref": "Member"}},
                  "Destination": {"Value": {"Ref": "Destination"}},
                  "Status": {"Value": {"Fn::GetAtt": ["Destination", "Status"]}}}}"""
                .formatted(enabled, features, frequency(stage), stage,
                        "new".equals(stage) ? ", \"Status\": \"Invited\"" : "", more);
    }

    private static String frequency(String stage) {
        return "old".equals(stage) ? "ONE_HOUR" : "FIFTEEN_MINUTES";
    }

    private static void assertDetector(String account, String id, String status, String stage,
                                       Map<String, String> features) {
        JsonPath detector = get(account, "/detector/" + id);
        assertEquals(status, detector.getString("status"));
        assertEquals(frequency(stage), detector.getString("findingPublishingFrequency"));
        assertEquals(Map.of("stage", stage, "kept", "1"), StackTags.others(detector.getMap("tags")));
        assertEquals(features, features(detector));
    }

    private static Map<String, String> features(JsonPath detector) {
        return detector.getMap("features.collectEntries { [it.name, it.status] }");
    }

    private static void assertMember(String account, String detector, String stage, String status) {
        JsonPath members = get(account, "/detector/" + detector + "/member");
        assertEquals(List.of(stage + "@example.com"), members.getList("members.email"));
        assertEquals(List.of(status), members.getList("members.relationshipStatus"));
    }

    private static void assertDestination(String account, String detector, String id, String stage) {
        JsonPath destination = get(account, "/detector/" + detector + "/publishingDestination/" + id);
        assertEquals("arn:aws:s3:::" + stage, destination.getString("destinationProperties.destinationArn"));
        assertEquals(stage + "-key", destination.getString("destinationProperties.kmsKeyArn"));
        assertEquals(Map.of("stage", stage, "kept", "1"), StackTags.others(destination.getMap("tags")));
    }

    private static CloudFormationClient client(String account) {
        return AwsTestClients.create(CloudFormationClient.builder(), account, Region.EU_WEST_3);
    }

    private static JsonPath get(String account, String path) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                        + "/20260101/eu-west-3/guardduty/aws4_request, SignedHeaders=host, Signature=test")
                .get(path).then().statusCode(200).extract().jsonPath();
    }
}
