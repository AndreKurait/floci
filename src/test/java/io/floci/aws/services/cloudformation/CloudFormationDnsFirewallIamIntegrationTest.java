package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack fills lists, changes rules and logs a VPC's queries only as its caller may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationDnsFirewallIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String LOGS = "arn:aws:s3:::query-logs";

    @Test
    void eachRuleNeedsTheRightToItsKindOfChange() {
        String list = list("one.example");
        String other = list("two.example");
        String make = allow("route53resolver:CreateFirewallRuleGroup", "route53resolver:DeleteFirewallRuleGroup");
        String create = "route53resolver:CreateFirewallRule";
        assertCreateRefused(caller(STACKS_ONLY, make), group(rule(list, 1)), create, "");
        deleteStack(root);
        Map<String, String> both = caller(STACKS_ONLY, allow("route53resolver:CreateFirewallRuleGroup", create));
        deploy("CreateStack", both, group(rule(list, 1)), "CREATE_COMPLETE");

        updateRefused(both, group(rule(list, 2)), "route53resolver:UpdateFirewallRule");
        updateRefused(both, group(rule(other, 1)), "route53resolver:DeleteFirewallRule");
        updateRefused(caller(STACKS_ONLY, allow("route53resolver:UpdateFirewallRule",
                "route53resolver:DeleteFirewallRule")), group(rule(other, 1)), create);
        deploy("UpdateStack", caller(STACKS_ONLY, allow("route53resolver:UpdateFirewallRule")), group(rule(list, 2)),
                "UPDATE_COMPLETE");

        deleteRefused(caller(STACKS_ONLY, allow("route53resolver:DeleteFirewallRuleGroup")),
                "route53resolver:DeleteFirewallRule");
        deleteRefused(caller(STACKS_ONLY, allow("route53resolver:DeleteFirewallRule")),
                "route53resolver:DeleteFirewallRuleGroup");
        call("ListFirewallRules", "\"FirewallRuleGroupId\": \"" + physicalId() + "\"", rootResolver())
                .statusCode(200).body(containsString(list));
        deleteStack(caller(STACKS_ONLY, allow("route53resolver:DeleteFirewallRule",
                "route53resolver:DeleteFirewallRuleGroup")));
    }

    @Test
    void aFileOfDomainsIsReadWithTheCallersRights() {
        String bucket = "dns-lists-" + suffix;
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1)) {
            s3.createBucket(r -> r.bucket(bucket));
            s3.putObject(r -> r.bucket(bucket).key("list.txt"), RequestBody.fromString("a.example"));
        }
        String template = resource("AWS::Route53Resolver::FirewallDomainList", "\"DomainFileUrl\": \"s3://" + bucket
                + "/list.txt\"");
        String make = allow("route53resolver:CreateFirewallDomainList", "route53resolver:DeleteFirewallDomainList");
        String rights = make + "," + allow("route53resolver:ImportFirewallDomains");
        assertCreateRefused(caller(STACKS_ONLY, make, allow("s3:GetObject")), template,
                "route53resolver:ImportFirewallDomains", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, rights), template, "s3:GetObject", "list.txt");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, rights, statement("Allow", "s3:GetObject",
                "arn:aws:s3:::" + bucket + "/list.txt")), template, "CREATE_COMPLETE");
        updateRefused(caller(STACKS_ONLY, make), resource("AWS::Route53Resolver::FirewallDomainList",
                "\"Domains\": [\"b.example\"]"), "route53resolver:UpdateFirewallDomains");
    }

    @Test
    void aVpcIsAddedOnlyToAConfigurationTheCallerMayUse() {
        String vpc;
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.64.0.0/16")).vpc().vpcId();
        }
        String mine = config("mine");
        String other = config("other");
        String arn = "arn:aws:route53resolver:us-east-1:" + account + ":resolver-query-log-config/" + mine;
        String associate = "route53resolver:AssociateResolverQueryLogConfig";
        String disassociate = "route53resolver:DisassociateResolverQueryLogConfig";
        String direct = direct("direct-", statement("Allow", associate, arn) + ","
                + statement("Allow", disassociate, arn));
        call("AssociateResolverQueryLogConfig", link(other, vpc), direct).statusCode(400)
                .body(containsString("is not authorized to perform: " + associate));
        call("AssociateResolverQueryLogConfig", link(mine, vpc), direct).statusCode(200);
        call("DisassociateResolverQueryLogConfig", link(mine, vpc), direct).statusCode(200);

        String type = "AWS::Route53Resolver::ResolverQueryLoggingConfigAssociation";
        Map<String, String> caller = caller(STACKS_ONLY, statement("Allow", associate, arn));
        assertCreateRefused(caller, resource(type, link(other, vpc)), associate, other);
        deleteStack(root);
        deploy("CreateStack", caller, resource(type, link(mine, vpc)), "CREATE_COMPLETE");
        deleteRefused(caller, disassociate);
        deleteStack(caller(STACKS_ONLY, statement("Allow", disassociate, arn)));
    }

    @Test
    void aGroupIsAssociatedAsTheCallerMayMakeAssociations() {
        String vpc;
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.65.0.0/16")).vpc().vpcId();
        }
        String group = call("CreateFirewallRuleGroup", "\"Name\": \"group\", \"CreatorRequestId\": \"group\"",
                rootResolver()).statusCode(200).extract().path("FirewallRuleGroup.Id");
        String members = "\"FirewallRuleGroupId\": \"" + group + "\", \"VpcId\": \"" + vpc
                + "\", \"Priority\": 101, \"Name\": \"link\"";
        String associate = "route53resolver:AssociateFirewallRuleGroup";
        String associations = "arn:aws:route53resolver:us-east-1:" + account + ":firewall-rule-group-association/*";
        String type = "AWS::Route53Resolver::FirewallRuleGroupAssociation";
        String denied = allow(associate) + "," + statement("Deny", associate, associations);
        String allowed = statement("Allow", associate, associations) + ","
                + allow("route53resolver:DisassociateFirewallRuleGroup");

        call("AssociateFirewallRuleGroup", members, direct("denied-", denied)).statusCode(400)
                .body(containsString("is not authorized to perform: " + associate));
        assertCreateRefused(caller(STACKS_ONLY, denied), resource(type, members), associate, associations);
        deleteStack(root);

        Map<String, String> caller = caller(STACKS_ONLY, allowed);
        deploy("CreateStack", caller, resource(type, members), "CREATE_COMPLETE");
        deleteStack(caller);
        call("AssociateFirewallRuleGroup", members + ", \"CreatorRequestId\": \"direct\"",
                direct("allowed-", allowed)).statusCode(200);
    }

    /** What signs the direct requests of a user with these statements. */
    private String direct(String name, String statements) {
        String key = EnforcementFixtures.createUser(cleanup, port(), auth(account, "iam"), name + suffix)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(port(), auth(account, "iam"), name + suffix, "inline",
                policyOf(statements));
        return auth(key, "route53resolver");
    }

    private String list(String domain) {
        String id = call("CreateFirewallDomainList", "\"Name\": \"list\", \"CreatorRequestId\": \"" + domain + "\"",
                rootResolver()).statusCode(200).extract().path("FirewallDomainList.Id");
        call("UpdateFirewallDomains", "\"FirewallDomainListId\": \"" + id + "\", \"Operation\": \"ADD\", "
                + "\"Domains\": [\"" + domain + "\"]", rootResolver()).statusCode(200);
        return id;
    }

    private String config(String name) {
        return call("CreateResolverQueryLogConfig", "\"Name\": \"" + name + "\", \"CreatorRequestId\": \"" + name
                + "\", \"DestinationArn\": \"" + LOGS + "\"", rootResolver()).statusCode(200).extract()
                .path("ResolverQueryLogConfig.Id");
    }

    private String rootResolver() {
        return auth(account, "route53resolver");
    }

    private ValidatableResponse call(String action, String members, String auth) {
        return Route53ResolverRequests.call(port(), action, "{" + members + "}", auth);
    }

    private static String link(String config, String vpc) {
        return "\"ResolverQueryLogConfigId\": \"" + config + "\", \"ResourceId\": \"" + vpc + "\"";
    }

    private static String rule(String list, int priority) {
        return "{\"FirewallDomainListId\": \"" + list + "\", \"Priority\": " + priority + ", \"Action\": \"ALLOW\"}";
    }

    private static String group(String rule) {
        return resource("AWS::Route53Resolver::FirewallRuleGroup", "\"FirewallRules\": [" + rule + "]");
    }

    private String physicalId() {
        return cfn("DescribeStackResource", root).formParam("LogicalResourceId", "Resource").when().post("/").then()
                .statusCode(200).extract().xmlPath().getString("**.find { it.name() == 'PhysicalResourceId' }");
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void deleteRefused(Map<String, String> caller, String action) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }
}
