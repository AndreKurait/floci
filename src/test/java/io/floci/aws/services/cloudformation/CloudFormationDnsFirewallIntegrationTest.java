package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** DNS Firewall, query logging and a VPC's Resolver configuration in stacks. */
@QuarkusTest
class CloudFormationDnsFirewallIntegrationTest {

    private static final String ACCOUNT = "639485271613";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20260101/us-east-1/route53resolver/aws4_request";
    private static final String FIREWALL = """
            {"Resources": {
              "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.62.0.0/16"}},
              "Denied": {"Type": "AWS::Route53Resolver::FirewallDomainList", "Properties": {"Name": "denied",
                "Tags": [{"Key": "step", "Value": "%1$s"}], %2$s}},
              "Allowed": {"Type": "AWS::Route53Resolver::FirewallDomainList", "Properties": {
                "Domains": ["good.example"]}},
              "Rules": {"Type": "AWS::Route53Resolver::FirewallRuleGroup", "Properties": {"Name": "rules",
                "Tags": [{"Key": "step", "Value": "%1$s"}], "FirewallRules": [%3$s]}},
              "Link": {"Type": "AWS::Route53Resolver::FirewallRuleGroupAssociation", "Properties": {
                "FirewallRuleGroupId": {"Ref": "Rules"}, "VpcId": {"Ref": "Vpc"}, "Name": "%1$s", "Priority": %4$d}},
              "Open": {"Type": "AWS::Route53Resolver::FirewallConfig", "Properties": {
                "ResourceId": {"Ref": "Vpc"}, "FirewallFailOpen": "%5$s"}}%6$s},
             "Outputs": {"Vpc": {"Value": {"Ref": "Vpc"}}, "Denied": {"Value": {"Ref": "Denied"}},
              "DeniedArn": {"Value": {"Fn::GetAtt": ["Denied", "Arn"]}}, "Rules": {"Value": {"Ref": "Rules"}},
              "RulesArn": {"Value": {"Fn::GetAtt": ["Rules", "Arn"]}}, "Link": {"Value": {"Ref": "Link"}},
              "Open": {"Value": {"Ref": "Open"}}, "OpenId": {"Value": {"Fn::GetAtt": ["Open", "Id"]}}}}""";
    private static final String DENY = """
            {"FirewallDomainListId": {"Ref": "Denied"}, "Priority": %d, "Action": "BLOCK", "BlockResponse": "%s"}""";
    private static final String ALLOW = """
            {"FirewallDomainListId": {"Ref": "Allowed"}, "Priority": 50, "Action": "ALLOW"}""";
    private static final String LOGGING = """
            {"Resources": {
              "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.63.0.0/16"}},
              "Logs": {"Type": "AWS::Logs::LogGroup", "Properties": {}},
              "Config": {"Type": "AWS::Route53Resolver::ResolverQueryLoggingConfig", "Properties": {
                "Name": "%1$s", "DestinationArn": {"Fn::GetAtt": ["Logs", "Arn"]}}},
              "Link": {"Type": "AWS::Route53Resolver::ResolverQueryLoggingConfigAssociation", "Properties": {
                "ResolverQueryLogConfigId": {"Ref": "Config"}, "ResourceId": {"Ref": "Vpc"}}},
              "Reverse": {"Type": "AWS::Route53Resolver::ResolverConfig", "Properties": {
                "ResourceId": {"Ref": "Vpc"}, "AutodefinedReverseFlag": "DISABLE"}}%2$s},
             "Outputs": {"Vpc": {"Value": {"Ref": "Vpc"}}, "Config": {"Value": {"Ref": "Config"}},
              "Link": {"Value": {"Ref": "Link"}},
              "Reverse": {"Value": {"Fn::GetAtt": ["Reverse", "AutodefinedReverse"]}}}}""";

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String stack = "dns-firewall-" + suffix;
    private CloudFormationClient cfn;

    @BeforeAll
    static void contentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        cfn.close();
    }

    @Test
    void aFirewallChangesInPlaceAndAFailedUpdatePutsItBack() {
        String inline = "\"Domains\": [\"bad.example\", \"*.Worse.example\"]";
        Stack created;
        try {
            created = CfnStackWaits.createStack(cfn, stack, FIREWALL.formatted("first", inline,
                    DENY.formatted(100, "NXDOMAIN") + "," + ALLOW, 200, "ENABLED", ""), "CREATE_COMPLETE");
            String before = state(created);
            assertEquals(List.of("*.worse.example.", "bad.example."), domains(created));
            assertEquals(List.of("ALLOW", "BLOCK"), rules(created).getList("FirewallRules.Action"));
            assertEquals("ENABLED", failOpen(created));
            assertEquals("arn:aws:route53resolver:us-east-1:" + ACCOUNT + ":firewall-config/"
                    + output(created, "OpenId"), output(created, "Open"));

            String changed = DENY.formatted(300, "NODATA");
            CfnStackWaits.updateStack(cfn, stack, FIREWALL.formatted("second", "\"Domains\": [\"other.example\"]",
                    changed, 400, "DISABLED", failingResourceAfter("Open")), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(before, state(created));

            Stack updated = CfnStackWaits.updateStack(cfn, stack, FIREWALL.formatted("second",
                    "\"Domains\": [\"other.example\"]", changed, 400, "DISABLED", ""), "UPDATE_COMPLETE");
            assertEquals(created.outputs(), updated.outputs());
            assertEquals(List.of("other.example."), domains(created));
            assertEquals(List.of("NODATA"), rules(created).getList("FirewallRules.BlockResponse"));
            assertEquals(List.of(300), rules(created).getList("FirewallRules.Priority"));
            assertEquals("second", link(created).getString("FirewallRuleGroupAssociation.Name"));
            assertEquals(400, link(created).getInt("FirewallRuleGroupAssociation.Priority"));
            assertEquals("DISABLED", failOpen(created));
            assertEquals(List.of("second"),
                    tags(output(created, "DeniedArn")).getList("Tags.findAll { !it.Key.startsWith('aws:') }.Value"));
            assertEquals(List.of("second"),
                    tags(output(created, "RulesArn")).getList("Tags.findAll { !it.Key.startsWith('aws:') }.Value"));
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
        gone("GetFirewallDomainList", "FirewallDomainListId", output(created, "Denied"));
        gone("GetFirewallRuleGroup", "FirewallRuleGroupId", output(created, "Rules"));
        gone("GetFirewallRuleGroupAssociation", "FirewallRuleGroupAssociationId", output(created, "Link"));
    }

    @Test
    void aListIsFilledFromAFileAndTheTemplatesOwnDomains() {
        String bucket = "dns-lists-" + suffix;
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1)) {
            s3.createBucket(r -> r.bucket(bucket));
            s3.putObject(r -> r.bucket(bucket).key("one.txt"), RequestBody.fromString("a.example\n\nB.example\n"));
            s3.putObject(r -> r.bucket(bucket).key("two.txt"), RequestBody.fromString("c.example"));
        }
        String file = "\"DomainFileUrl\": \"s3://" + bucket + "/%s\"";
        try {
            Stack created = CfnStackWaits.createStack(cfn, stack, FIREWALL.formatted("first",
                    file.formatted("one.txt") + ", \"Domains\": [\"own.example\"]", ALLOW, 200, "ENABLED", ""),
                    "CREATE_COMPLETE");
            assertEquals(List.of("a.example.", "b.example.", "own.example."), domains(created));
            CfnStackWaits.updateStack(cfn, stack, FIREWALL.formatted("second", file.formatted("two.txt"), ALLOW, 200,
                    "ENABLED", ""), "UPDATE_COMPLETE");
            assertEquals(List.of("c.example."), domains(created));
            CfnStackWaits.updateStack(cfn, stack, FIREWALL.formatted("third", file.formatted("none.txt"), ALLOW, 200,
                    "ENABLED", ""), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of("c.example."), domains(created));
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
    }

    @Test
    void queryLoggingIsReplacedAndTheReverseRulesComeBackWithTheDelete() {
        Stack created;
        try {
            created = CfnStackWaits.createStack(cfn, stack, LOGGING.formatted("first", ""), "CREATE_COMPLETE");
            String config = output(created, "Config");
            assertEquals("DISABLED", output(created, "Reverse"));
            assertEquals(config, call("GetResolverQueryLogConfigAssociation", "ResolverQueryLogConfigAssociationId",
                    output(created, "Link")).getString("ResolverQueryLogConfigAssociation.ResolverQueryLogConfigId"));

            CfnStackWaits.updateStack(cfn, stack, LOGGING.formatted("second", failingResourceAfter("Link")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("first", call("GetResolverQueryLogConfig", "ResolverQueryLogConfigId", config)
                    .getString("ResolverQueryLogConfig.Name"));
            assertEquals(1, call("ListResolverQueryLogConfigs", null, null).getInt("TotalCount"));

            Stack updated = CfnStackWaits.updateStack(cfn, stack, LOGGING.formatted("second", ""), "UPDATE_COMPLETE");
            assertNotEquals(config, output(updated, "Config"));
            gone("GetResolverQueryLogConfig", "ResolverQueryLogConfigId", config);
            created = updated;
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
        gone("GetResolverQueryLogConfig", "ResolverQueryLogConfigId", output(created, "Config"));
        assertEquals(0, call("ListResolverQueryLogConfigAssociations", null, null).getInt("TotalCount"));
        String vpc = output(created, "Vpc");
        assertEquals(List.of(), call("ListResolverConfigs", null, null).getList(
                "ResolverConfigs.findAll { it.ResourceId == '" + vpc + "' && it.AutodefinedReverse == 'DISABLED' }"));
    }

    /** What the stack's firewall is, without the times of its changes. */
    private static String state(Stack stack) {
        return domains(stack) + rules(stack).getList("FirewallRules.collect { [it.FirewallDomainListId, it.Priority, "
                + "it.Action, it.BlockResponse, it.Name, it.CreatorRequestId] }").toString()
                + link(stack).getString("FirewallRuleGroupAssociation.Name")
                + link(stack).getString("FirewallRuleGroupAssociation.Priority") + failOpen(stack)
                + tags(output(stack, "DeniedArn")).getList("Tags") + tags(output(stack, "RulesArn")).getList("Tags");
    }

    private static List<String> domains(Stack stack) {
        return call("ListFirewallDomains", "FirewallDomainListId", output(stack, "Denied")).getList("Domains");
    }

    private static JsonPath rules(Stack stack) {
        return call("ListFirewallRules", "FirewallRuleGroupId", output(stack, "Rules"));
    }

    private static JsonPath link(Stack stack) {
        return call("GetFirewallRuleGroupAssociation", "FirewallRuleGroupAssociationId", output(stack, "Link"));
    }

    private static String failOpen(Stack stack) {
        return call("GetFirewallConfig", "ResourceId", output(stack, "Vpc"))
                .getString("FirewallConfig.FirewallFailOpen");
    }

    private static JsonPath tags(String arn) {
        return call("ListTagsForResource", "ResourceArn", arn);
    }

    private static void gone(String action, String member, String id) {
        Route53ResolverRequests.call(action, "{\"" + member + "\": \"" + id + "\"}", AUTH)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    private static JsonPath call(String action, String member, String id) {
        String body = member == null ? "{}" : "{\"" + member + "\": \"" + id + "\"}";
        return Route53ResolverRequests.call(action, body, AUTH).statusCode(200).extract().jsonPath();
    }
}
