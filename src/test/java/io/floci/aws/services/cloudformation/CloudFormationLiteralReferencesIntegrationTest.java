package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.floci.aws.testing.CfnRequests.deploy;
import static io.floci.aws.testing.CfnRequests.physicalId;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A template that names another stack's resources by the ids they have in production, and a monitor of another alarm
 * system, deploys unchanged when Floci's settings give those resources these ids.
 */
@QuarkusTest
@TestProfile(CloudFormationLiteralReferencesIntegrationTest.ProductionIds.class)
class CloudFormationLiteralReferencesIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261223/us-east-1/cloudformation/aws4_request";
    private static final String SCOPE = "000000000000/us-east-1/";
    private static final String NETWORK = "literal-network";
    private static final String SERVICE = "literal-service";
    private static final String OTHER = "literal-other";
    private static final String VPC_ID = "vpc-0a1b2c3d4e5f60718";
    private static final String SUBNET_ID = "subnet-0b1c2d3e4f5a60718";
    private static final String GROUP_ID = "sg-0c1d2e3f4a5b60718";
    private static final String PREFIX_LIST_ID = "pl-0d1e2f3a";
    /** Outside the range from which Floci takes the others. */
    private static final String ELASTIC_IP = "192.88.99.17";
    private static final String KEY_ID = "1a2b3c4d-5e6f-4a1b-8c2d-3e4f5a6b7c8d";
    private static final String STREAM_LABEL = "2024-01-04T12:39:11.252";

    public static class ProductionIds implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci.services.cloudformation.physical-ids", String.join(",",
                            SCOPE + NETWORK + "/Vpc=" + VPC_ID, SCOPE + NETWORK + "/Subnet=" + SUBNET_ID,
                            SCOPE + NETWORK + "/Group=" + GROUP_ID, SCOPE + NETWORK + "/Callers=" + PREFIX_LIST_ID,
                            SCOPE + NETWORK + "/Secrets=" + KEY_ID, SCOPE + OTHER + "/TakenKey=" + KEY_ID,
                            SCOPE + NETWORK + "/Outgoing=" + ELASTIC_IP, SCOPE + OTHER + "/TakenIp=" + ELASTIC_IP,
                            SCOPE + OTHER + "/PrivateIp=10.0.0.1", SCOPE + OTHER + "/OddIp=" + SUBNET_ID,
                            SCOPE + OTHER + "/OddKey=" + VPC_ID,
                            SCOPE + OTHER + "/Taken=" + VPC_ID, SCOPE + OTHER + "/TakenList=" + PREFIX_LIST_ID,
                            SCOPE + OTHER + "/Queue=" + VPC_ID),
                    "floci.services.dynamodb.stream-labels", SCOPE + "literal-orders=" + STREAM_LABEL,
                    "floci.services.appconfig.accept-external-monitors", "true");
        }
    }

    private static final String NETWORK_TEMPLATE = """
            {"Resources": {
              "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "%1$s.0.0/16"}},
              "Subnet": {"Type": "AWS::EC2::Subnet",
                         "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "%1$s.1.0/24"}},
              "Group": {"Type": "AWS::EC2::SecurityGroup",
                        "Properties": {"VpcId": {"Ref": "Vpc"}, "GroupDescription": "tasks"}},
              "Callers": {"Type": "AWS::EC2::PrefixList", "Properties": {
                "PrefixListName": "callers", "AddressFamily": "IPv4", "MaxEntries": 1,
                "Entries": [{"Cidr": "192.0.2.0/24"}]}},
              "Secrets": {"Type": "AWS::KMS::Key", "Properties": {"Description": "of the tasks"}},
              "Outgoing": {"Type": "AWS::EC2::EIP", "Properties": {"Domain": "vpc"}},
              "Orders": {"Type": "AWS::DynamoDB::Table", "Properties": {
                "TableName": "literal-orders", "BillingMode": "PAY_PER_REQUEST",
                "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                "StreamSpecification": {"StreamViewType": "NEW_IMAGE"}}}}}
            """;

    private static final String SERVICE_TEMPLATE = """
            {"Resources": {
              "FromCallers": {"Type": "AWS::EC2::SecurityGroupIngress", "Properties": {
                "GroupId": "%2$s", "IpProtocol": "tcp", "FromPort": 443, "ToPort": 443,
                "SourcePrefixListId": "%4$s"}},
              "Function": {"Type": "AWS::Lambda::Function", "Properties": {
                "FunctionName": "literal-consumer", "Runtime": "nodejs20.x", "Handler": "index.handler",
                "Role": "arn:aws:iam::000000000000:role/consumer",
                "Code": {"ZipFile": "exports.handler = async () => 'done';"},
                "VpcConfig": {"SubnetIds": ["%1$s"], "SecurityGroupIds": ["%2$s"]}}},
              "Source": {"Type": "AWS::Lambda::EventSourceMapping", "Properties": {
                "FunctionName": {"Ref": "Function"}, "StartingPosition": "LATEST", "Enabled": false,
                "EventSourceArn": "arn:aws:dynamodb:us-east-1:000000000000:table/literal-orders/stream/%3$s"}},
              "Application": {"Type": "AWS::AppConfig::Application", "Properties": {"Name": "literal-app"}},
              "Environment": {"Type": "AWS::AppConfig::Environment", "Properties": {
                "ApplicationId": {"Ref": "Application"}, "Name": "production",
                "Monitors": [{"AlarmArn": "orders pager"}]}},
              "Profile": {"Type": "AWS::AppConfig::ConfigurationProfile", "Properties": {
                "ApplicationId": {"Ref": "Application"}, "Name": "limits", "LocationUri": "hosted"}},
              "Version": {"Type": "AWS::AppConfig::HostedConfigurationVersion", "Properties": {
                "ApplicationId": {"Ref": "Application"}, "ConfigurationProfileId": {"Ref": "Profile"},
                "Content": "{}", "ContentType": "application/json"}},
              "Strategy": {"Type": "AWS::AppConfig::DeploymentStrategy", "Properties": {
                "Name": "literal-at-once", "DeploymentDurationInMinutes": 0, "GrowthFactor": 100,
                "FinalBakeTimeInMinutes": 0, "ReplicateTo": "NONE"}},
              "Deployment": {"Type": "AWS::AppConfig::Deployment", "Properties": {
                "ApplicationId": {"Ref": "Application"}, "EnvironmentId": {"Ref": "Environment"},
                "ConfigurationProfileId": {"Ref": "Profile"}, "ConfigurationVersion": {"Ref": "Version"},
                "DeploymentStrategyId": {"Ref": "Strategy"}}}}}
            """.formatted(SUBNET_ID, GROUP_ID, STREAM_LABEL, PREFIX_LIST_ID);

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteStacks() {
        for (String stack : List.of(SERVICE, OTHER, NETWORK)) {
            delete(stack);
        }
    }

    @Test
    void aTemplateWithLiteralIdsDeploysAgainstTheStackThatHasThem() throws Exception {
        for (String range : List.of("10.61", "10.62")) {
            deploy("CreateStack", NETWORK, NETWORK_TEMPLATE.formatted(range), CFN_AUTH, "CREATE_COMPLETE");
            assertEquals(List.of(VPC_ID, SUBNET_ID, GROUP_ID, PREFIX_LIST_ID, KEY_ID, ELASTIC_IP), List.of(
                    physicalId(NETWORK, "Vpc", CFN_AUTH), physicalId(NETWORK, "Subnet", CFN_AUTH),
                    physicalId(NETWORK, "Group", CFN_AUTH), physicalId(NETWORK, "Callers", CFN_AUTH),
                    physicalId(NETWORK, "Secrets", CFN_AUTH), physicalId(NETWORK, "Outgoing", CFN_AUTH)));
            assertEquals(0, kms("ListGrants", "{\"KeyId\": \"" + KEY_ID + "\"}").path("Grants").size(),
                    "a grant on the key of before");
            kms("CreateGrant", "{\"KeyId\": \"" + KEY_ID + "\", \"Operations\": [\"Decrypt\"], "
                    + "\"GranteePrincipal\": \"arn:aws:iam::000000000000:root\"}");

            deploy("CreateStack", SERVICE, SERVICE_TEMPLATE, CFN_AUTH, "CREATE_COMPLETE");

            // A stack created anew gets the same ids again.
            delete(SERVICE);
            delete(NETWORK);
        }
    }

    @Test
    void aReplacementGetsAGeneratedId() {
        deploy("CreateStack", NETWORK, NETWORK_TEMPLATE.formatted("10.63"), CFN_AUTH, "CREATE_COMPLETE");

        deploy("UpdateStack", NETWORK, NETWORK_TEMPLATE.formatted("10.64"), CFN_AUTH, "UPDATE_COMPLETE");

        String replacement = physicalId(NETWORK, "Vpc", CFN_AUTH);
        assertTrue(replacement.startsWith("vpc-"), replacement);
        assertNotEquals(VPC_ID, replacement);
    }

    @Test
    void anIdThatIsTakenOrNotForTheTypeFailsItsResource() {
        deploy("CreateStack", NETWORK, NETWORK_TEMPLATE.formatted("10.65"), CFN_AUTH, "CREATE_COMPLETE");

        deploy("CreateStack", OTHER, """
                {"Resources": {"Taken": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.66.0.0/16"}}}}
                """, CFN_AUTH, "ROLLBACK_COMPLETE");
        assertFailure("The id '" + VPC_ID + "' is already in use");
        delete(OTHER);

        deploy("CreateStack", OTHER, """
                {"Resources": {"TakenList": {"Type": "AWS::EC2::PrefixList", "Properties": {
                  "PrefixListName": "others", "AddressFamily": "IPv4", "MaxEntries": 1}}}}
                """, CFN_AUTH, "ROLLBACK_COMPLETE");
        assertFailure("The id '" + PREFIX_LIST_ID + "' is already in use");
        delete(OTHER);

        for (Map.Entry<String, String> key : Map.of("TakenKey", "Key already exists",
                "OddKey", "The id '" + VPC_ID + "' is not one of a KMS key").entrySet()) {
            deploy("CreateStack", OTHER, "{\"Resources\": {\"" + key.getKey() + "\": {\"Type\": \"AWS::KMS::Key\"}}}",
                    CFN_AUTH, "ROLLBACK_COMPLETE");
            assertFailure(key.getValue());
            delete(OTHER);
        }

        for (Map.Entry<String, String> address : Map.of("TakenIp", "The id '" + ELASTIC_IP + "' is already in use",
                "PrivateIp", "The id '10.0.0.1' is not one of an Elastic IP",
                "OddIp", "The id '" + SUBNET_ID + "' is not one of an Elastic IP").entrySet()) {
            deploy("CreateStack", OTHER, "{\"Resources\": {\"" + address.getKey()
                    + "\": {\"Type\": \"AWS::EC2::EIP\"}}}", CFN_AUTH, "ROLLBACK_COMPLETE");
            assertFailure(address.getValue());
            delete(OTHER);
        }

        deploy("CreateStack", OTHER, """
                {"Resources": {"Queue": {"Type": "AWS::SQS::Queue"}}}
                """, CFN_AUTH, "ROLLBACK_COMPLETE");
        assertFailure("floci.services.cloudformation.physical-ids cannot give a resource of type AWS::SQS::Queue the id "
                + VPC_ID);
    }

    private static JsonNode kms(String action, String body) throws Exception {
        return RestAssuredJsonUtils.awsActionJson("TrentService", action, body);
    }

    private static void assertFailure(String reason) {
        cfn("DescribeStackEvents", OTHER).header("Authorization", CFN_AUTH)
            .when().post("/").then().statusCode(200).body(containsString(reason.replace("'", "&apos;")));
    }

    private static void delete(String stack) {
        cfn("DeleteStack", stack).header("Authorization", CFN_AUTH).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }
}
