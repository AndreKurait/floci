package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.ManagedPrefixList;
import software.amazon.awssdk.services.ec2.model.SecurityGroupRule;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.QueryRequests.postUnsignedQuery;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The shape the CDK emits for a service security group with gateway-endpoint egress: two standalone egress rules
 * on one group, same protocol and port, each to the prefix list an AwsCustomResource lookup returns for a
 * {@code prefix-list-name} filter ({@code PrefixLists.0.PrefixListId}). The rules differ only in their
 * destination, so both are kept, as on EC2.
 */
@QuarkusTest
class CloudFormationPrefixListEgressPairIntegrationTest {

    private static final String SERVICE_TOKEN = "arn:aws:lambda:eu-west-1:000000000000:function:prefix-list-lookup";

    @InjectMock
    LambdaService lambdaService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void stubLookup() {
        CustomResourceProbe.stub(lambdaService, SERVICE_TOKEN, "lookup").physicalId(event ->
                event.path("ResourceProperties").path("Create").asString().contains("dynamodb")
                        ? "dynamodb-prefix-list" : "s3-prefix-list").data(event -> {
            // What the CDK handler does: call describeManagedPrefixLists and flatten the response.
            JsonNode call = JacksonConfig.jsonMapper().readTree(event.path("ResourceProperties").path("Create").asString());
            String name = call.path("parameters").path("Filters").get(0).path("Values").get(0).asString();
            try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.EU_WEST_1)) {
                List<ManagedPrefixList> lists = ec2.describeManagedPrefixLists(r -> r.filters(
                        Filter.builder().name("prefix-list-name").values(name).build())).prefixLists();
                return lists.isEmpty() ? Map.of()
                        : Map.of("PrefixLists.0.PrefixListId", lists.get(0).prefixListId(),
                                "PrefixLists.0.PrefixListName", lists.get(0).prefixListName());
            }
        });
    }

    @Test
    void s3AndDynamoDbEgressRulesOnOneGroupAreDistinct() {
        String stack = "pl-egress-pair-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources":{
                  "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.91.0.0/16"}},
                  "Sg":{"Type":"AWS::EC2::SecurityGroup","Properties":{"GroupDescription":"serving","VpcId":{"Ref":"Vpc"},
                    "SecurityGroupEgress":[{"IpProtocol":"tcp","FromPort":443,"ToPort":443,"CidrIp":"10.91.0.0/16"}]}},
                  "S3Lookup":{"Type":"Custom::AWS","Properties":{"ServiceToken":"%1$s","InstallLatestAwsSdk":false,
                    "Create":"{\\"service\\":\\"EC2\\",\\"action\\":\\"describeManagedPrefixLists\\",\\"parameters\\":{\\"Filters\\":[{\\"Name\\":\\"prefix-list-name\\",\\"Values\\":[\\"com.amazonaws.eu-west-1.s3\\"]}]}}"}},
                  "DdbLookup":{"Type":"Custom::AWS","Properties":{"ServiceToken":"%1$s","InstallLatestAwsSdk":false,
                    "Create":"{\\"service\\":\\"EC2\\",\\"action\\":\\"describeManagedPrefixLists\\",\\"parameters\\":{\\"Filters\\":[{\\"Name\\":\\"prefix-list-name\\",\\"Values\\":[\\"com.amazonaws.eu-west-1.dynamodb\\"]}]}}"}},
                  "ToS3":{"Type":"AWS::EC2::SecurityGroupEgress","Properties":{"GroupId":{"Fn::GetAtt":["Sg","GroupId"]},
                    "IpProtocol":"tcp","FromPort":443,"ToPort":443,"Description":"to S3",
                    "DestinationPrefixListId":{"Fn::GetAtt":["S3Lookup","PrefixLists.0.PrefixListId"]}}},
                  "ToDdb":{"Type":"AWS::EC2::SecurityGroupEgress","Properties":{"GroupId":{"Fn::GetAtt":["Sg","GroupId"]},
                    "IpProtocol":"tcp","FromPort":443,"ToPort":443,"Description":"to DynamoDB",
                    "DestinationPrefixListId":{"Fn::GetAtt":["DdbLookup","PrefixLists.0.PrefixListId"]}}}}}
                """.formatted(SERVICE_TOKEN);
        String stackId = XmlParser.extractFirst(postUnsignedQuery(Map.of(
                "Action", "CreateStack", "StackName", stack, "TemplateBody", template)), "StackId", null);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE");

        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1)) {
            // The stack is in the default region; its two rules are found by their descriptions.
            List<SecurityGroupRule> rules = ec2.describeSecurityGroupRules(r -> { }).securityGroupRules().stream()
                    .filter(rule -> rule.description() != null
                            && (rule.description().equals("to S3") || rule.description().equals("to DynamoDB")))
                    .toList();
            assertEquals(2, rules.size(), rules.toString());
            assertEquals(Set.of("pl-63a5400a", "pl-02cd2c6b"),
                    rules.stream().map(SecurityGroupRule::prefixListId).collect(Collectors.toSet()),
                    "each rule names the list its lookup returned");
            assertNotEquals(rules.get(0).prefixListId(), rules.get(1).prefixListId());
        }
        CfnStackWaits.deleteStackAndVerifyStatus(stack, stackId, null);
    }
}
