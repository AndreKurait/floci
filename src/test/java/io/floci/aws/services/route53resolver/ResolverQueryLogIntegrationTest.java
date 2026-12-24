package io.floci.aws.services.route53resolver;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;

/** Query logging configurations, DNS Firewall rule groups and a VPC's Resolver configuration over HTTP. */
@QuarkusTest
class ResolverQueryLogIntegrationTest {

    private static final String ACCOUNT = "111100007521";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20260101/us-east-1/route53resolver/aws4_request";

    private String vpc;

    @BeforeAll
    static void contentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void aVpc() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.61.0.0/16")).vpc().vpcId();
        }
    }

    @Test
    void aConfigurationIsDeletedOnlyOnceNoVpcUsesIt() {
        String id = config("first", "arn:aws:s3:::first-logs");
        String link = call("AssociateResolverQueryLogConfig", link(id)).statusCode(200)
                .body("ResolverQueryLogConfigAssociation.Id", startsWith("rqlca-"))
                .body("ResolverQueryLogConfigAssociation.Status", equalTo("ACTIVE"))
                .extract().path("ResolverQueryLogConfigAssociation.Id");
        refused("ResourceExistsException", "AssociateResolverQueryLogConfig", link(id));
        refused("ResourceNotFoundException", "AssociateResolverQueryLogConfig",
                "{\"ResolverQueryLogConfigId\": \"" + id + "\", \"ResourceId\": \"vpc-00000000000000000\"}");
        call("GetResolverQueryLogConfig", named(id)).statusCode(200)
                .body("ResolverQueryLogConfig.AssociationCount", equalTo(1))
                .body("ResolverQueryLogConfig.Status", equalTo("CREATED"));
        refused("InvalidRequestException", "DeleteResolverQueryLogConfig", named(id));
        call("ListResolverQueryLogConfigAssociations", "{\"Filters\": [{\"Name\": \"ResourceId\", \"Values\": [\"" + vpc
                + "\"]}]}").statusCode(200).body("ResolverQueryLogConfigAssociations.Id", contains(link))
                .body("TotalFilteredCount", equalTo(1));

        call("DisassociateResolverQueryLogConfig", link(id)).statusCode(200);
        refused("ResourceNotFoundException", "DisassociateResolverQueryLogConfig", link(id));
        refused("ResourceNotFoundException", "GetResolverQueryLogConfigAssociation",
                "{\"ResolverQueryLogConfigAssociationId\": \"" + link + "\"}");
        call("DeleteResolverQueryLogConfig", named(id)).statusCode(200);
        refused("ResourceNotFoundException", "GetResolverQueryLogConfig", named(id));
    }

    @Test
    void configurationsAreFilteredAndSorted() {
        String logs = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:/dns";
        String beta = config("sort-beta", logs);
        String alpha = config("sort-alpha", logs);
        config("sort-gamma", "arn:aws:s3:::sorted-logs");

        String filters = "\"Filters\": [{\"Name\": \"Destination\", \"Values\": [\"CloudWatchLogs\"]}], "
                + "\"SortBy\": \"Name\"";
        call("ListResolverQueryLogConfigs", "{" + filters + "}").statusCode(200)
                .body("ResolverQueryLogConfigs.Id", contains(alpha, beta))
                .body("TotalFilteredCount", equalTo(2));
        String next = call("ListResolverQueryLogConfigs", "{" + filters + ", \"SortOrder\": \"DESCENDING\", "
                + "\"MaxResults\": 1}").statusCode(200).body("ResolverQueryLogConfigs.Id", contains(beta))
                .extract().path("NextToken");
        call("ListResolverQueryLogConfigs", "{" + filters + ", \"SortOrder\": \"DESCENDING\", \"NextToken\": \"" + next
                + "\"}").statusCode(200).body("ResolverQueryLogConfigs.Id", contains(alpha));
        refused("InvalidParameterException", "ListResolverQueryLogConfigs", "{\"SortBy\": \"Color\"}");
        refused("InvalidParameterException", "CreateResolverQueryLogConfig", "{\"Name\": \"queue\", "
                + "\"CreatorRequestId\": \"queue\", \"DestinationArn\": \"arn:aws:sqs:us-east-1:" + ACCOUNT + ":q\"}");
        refused("ResourceExistsException", "CreateResolverQueryLogConfig", "{\"Name\": \"other\", "
                + "\"CreatorRequestId\": \"sort-beta\", \"DestinationArn\": \"" + logs + "\"}");
    }

    @Test
    void theReverseRulesOfAVpcAreOnUntilTurnedOff() {
        String resource = "\"ResourceId\": \"" + vpc + "\"";
        String id = call("GetResolverConfig", "{" + resource + "}").statusCode(200)
                .body("ResolverConfig.AutodefinedReverse", equalTo("ENABLED")).extract().path("ResolverConfig.Id");
        call("UpdateResolverConfig", "{" + resource + ", \"AutodefinedReverseFlag\": \"DISABLE\"}").statusCode(200)
                .body("ResolverConfig.AutodefinedReverse", equalTo("DISABLED"))
                .body("ResolverConfig.Id", equalTo(id));
        call("GetResolverConfig", "{" + resource + "}").statusCode(200)
                .body("ResolverConfig.AutodefinedReverse", equalTo("DISABLED"));
        call("ListResolverConfigs", "{}").statusCode(200)
                .body("ResolverConfigs.findAll { it.ResourceId == '" + vpc + "' }", hasSize(1));
        refused("InvalidParameterException", "UpdateResolverConfig",
                "{" + resource + ", \"AutodefinedReverseFlag\": \"OFF\"}");
    }

    @Test
    void aFirewallRuleGroupAndItsAssociationHaveTags() {
        String group = call("CreateFirewallRuleGroup", "{\"Name\": \"tagged\", \"CreatorRequestId\": \"tagged\", "
                + "\"Tags\": [{\"Key\": \"env\", \"Value\": \"dev\"}]}").statusCode(200)
                .body("FirewallRuleGroup.StatusMessage", equalTo("Created Firewall Rule Group"))
                .extract().path("FirewallRuleGroup.Id");
        String arn = "arn:aws:route53resolver:us-east-1:" + ACCOUNT + ":firewall-rule-group/" + group;
        call("ListTagsForResource", "{\"ResourceArn\": \"" + arn + "\"}").statusCode(200)
                .body("Tags.Value", contains("dev"));
        String link = call("AssociateFirewallRuleGroup", "{\"Name\": \"link\", \"CreatorRequestId\": \"link\", "
                + "\"FirewallRuleGroupId\": \"" + group + "\", \"VpcId\": \"" + vpc + "\", \"Priority\": 101}")
                .statusCode(200).extract().path("FirewallRuleGroupAssociation.Arn");
        call("TagResource", "{\"ResourceArn\": \"" + link + "\", \"Tags\": [{\"Key\": \"a\", \"Value\": \"b\"}]}")
                .statusCode(200);
        call("ListTagsForResource", "{\"ResourceArn\": \"" + link + "\"}").statusCode(200)
                .body("Tags.Key", contains("a"));
        call("ListFirewallRules", "{\"FirewallRuleGroupId\": \"" + group + "\"}").statusCode(200)
                .body("FirewallRules", hasSize(0));
        call("DisassociateFirewallRuleGroup", "{\"FirewallRuleGroupAssociationId\": \""
                + link.substring(link.indexOf('/') + 1) + "\"}").statusCode(200)
                .body("FirewallRuleGroupAssociation.Status", equalTo("DELETING"));
        call("DeleteFirewallRuleGroup", "{\"FirewallRuleGroupId\": \"" + group + "\"}").statusCode(200);
        refused("ResourceNotFoundException", "ListTagsForResource", "{\"ResourceArn\": \"" + arn + "\"}");
    }

    private static String config(String name, String destination) {
        return call("CreateResolverQueryLogConfig", "{\"Name\": \"" + name + "\", \"CreatorRequestId\": \"" + name
                + "\", \"DestinationArn\": \"" + destination + "\"}").statusCode(200)
                .body("ResolverQueryLogConfig.Id", startsWith("rqlc-"))
                .extract().path("ResolverQueryLogConfig.Id");
    }

    private static String named(String id) {
        return "{\"ResolverQueryLogConfigId\": \"" + id + "\"}";
    }

    private String link(String id) {
        return "{\"ResolverQueryLogConfigId\": \"" + id + "\", \"ResourceId\": \"" + vpc + "\"}";
    }

    private static void refused(String code, String action, String body) {
        call(action, body).statusCode(400).body("__type", equalTo(code));
    }

    private static ValidatableResponse call(String action, String body) {
        return Route53ResolverRequests.call(action, body, AUTH);
    }
}
