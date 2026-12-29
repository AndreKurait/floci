package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code glue:VpcIds}, {@code glue:SubnetIds} and {@code glue:SecurityGroupIds} are the network of the connections a
 * job names, whether its caller or a stack defines it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class GlueJobConnectionIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ALL = statement("Allow", "*", "*");
    private static final String CREATE = "glue:CreateJob";
    private static final String UPDATE = "glue:UpdateJob";
    private static final String OTHERS_ACTIONS = "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + CREATE
            + "\",\"" + UPDATE + "\"]}";
    private static final String VPCS = "glue:VpcIds";
    private static final String OWN = "own";
    private static final String OTHER = "other";
    /** A connection without a subnet, one whose subnet doesn't exist, and a name no connection has. */
    private static final String PLAIN = "plain";
    private static final String GONE = "gone";
    private static final String MISSING = "missing";
    private static final String OWN_GROUP = "sg-0a1b2c3d4e5f60718";
    private static final String OTHER_GROUP = "sg-0a1b2c3d4e5f60719";

    private final String job = "job-" + suffix;
    private final String role = "arn:aws:iam::" + account + ":role/job";
    private String ownVpc;
    private String otherVpc;
    private String otherSubnet;

    @BeforeEach
    void createConnections() {
        ownVpc = Ec2Requests.createVpc(account, "10.71.0.0/16");
        otherVpc = Ec2Requests.createVpc(account, "10.72.0.0/16");
        otherSubnet = Ec2Requests.createSubnet(account, otherVpc, "10.72.1.0/24");
        connection(OWN, Ec2Requests.createSubnet(account, ownVpc, "10.71.1.0/24"), OWN_GROUP);
        connection(OTHER, otherSubnet, OTHER_GROUP);
        connection(GONE, "subnet-0a1b2c3d4e5f60718", OWN_GROUP);
        glue("CreateConnection", root, """
                {"ConnectionInput": {"Name": "%s", "ConnectionType": "NETWORK", "ConnectionProperties": {}}}"""
                .formatted(PLAIN)).statusCode(200);
    }

    @Test
    void aJobIsAllowedByTheNetworkOfTheConnectionsItNames() {
        Map<String, String> caller = caller(OTHERS_ACTIONS,
                on("Allow", "ForAnyValue:StringLike", CREATE, VPCS, ownVpc),
                on("Allow", "ForAnyValue:StringLike", UPDATE, VPCS, ownVpc));

        assertDenied(create(caller, job), CREATE);
        for (String refused : new String[] {OTHER, PLAIN, GONE, MISSING}) {
            assertDenied(create(caller, job, refused), CREATE);
        }
        create(caller, job, OWN).statusCode(200);

        // An update that names no connection takes them away.
        assertDenied(update(caller), UPDATE);
        assertDenied(update(caller, OTHER), UPDATE);
        assertDenied(update(caller, MISSING), UPDATE);
        update(caller, OWN, PLAIN).statusCode(200);
    }

    @Test
    void aJobIsDeniedByTheNetworkOfAnyConnectionItNames() {
        Map<String, String> outside = caller(ALL, on("Deny", "Null", CREATE, VPCS, "true"));
        assertDenied(create(outside, "outside-" + suffix), CREATE);
        assertDenied(create(outside, "outside-" + suffix, PLAIN), CREATE);
        assertDenied(create(outside, "outside-" + suffix, MISSING), CREATE);
        create(outside, "outside-" + suffix, OWN).statusCode(200);

        Map<String, String> vpc = caller(ALL, on("Deny", "ForAnyValue:StringEquals", CREATE, VPCS, otherVpc));
        assertDenied(create(vpc, "vpc-" + suffix, OWN, OTHER), CREATE);
        assertDenied(create(vpc, "vpc-" + suffix, GONE), CREATE);
        create(vpc, "vpc-" + suffix, OWN).statusCode(200);

        Map<String, String> subnet = caller(ALL,
                on("Deny", "ForAnyValue:StringEquals", CREATE, "glue:SubnetIds", otherSubnet));
        assertDenied(create(subnet, "subnet-" + suffix, OWN, OTHER), CREATE);
        create(subnet, "subnet-" + suffix, OWN, GONE).statusCode(200);

        Map<String, String> group = caller(ALL,
                on("Deny", "ForAnyValue:StringEquals", CREATE, "glue:SecurityGroupIds", OTHER_GROUP));
        assertDenied(create(group, "group-" + suffix, OWN, OTHER), CREATE);
        create(group, "group-" + suffix, OWN).statusCode(200);

        // A policy that says nothing of the network lets a job name a connection that isn't there.
        create(caller(ALL), "missing-" + suffix, MISSING).statusCode(200);
    }

    @Test
    void aStackDefinesAJobOnlyInTheNetworkThePolicyNames() {
        Map<String, String> caller = caller(OTHERS_ACTIONS,
                on("Allow", "ForAnyValue:StringEquals", CREATE, VPCS, ownVpc),
                on("Allow", "ForAnyValue:StringEquals", UPDATE, VPCS, ownVpc));

        assertCreateRefused(caller, template(OTHER), CREATE, "job/" + job);
        deleteStack(root);
        assertCreateRefused(caller, template(), CREATE, "job/" + job);
        deleteStack(root);
        deploy("CreateStack", caller, template(OWN), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template(OTHER), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + UPDATE));
        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                on("Deny", "ForAnyValue:StringEquals", UPDATE, VPCS, ownVpc)), template(OTHER), UPDATE);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private void connection(String name, String subnet, String group) {
        glue("CreateConnection", root, """
                {"ConnectionInput": {"Name": "%s", "ConnectionType": "NETWORK", "ConnectionProperties": {},
                  "PhysicalConnectionRequirements": {"SubnetId": "%s", "SecurityGroupIdList": ["%s"]}}}"""
                .formatted(name, subnet, group)).statusCode(200);
    }

    private ValidatableResponse create(Map<String, String> caller, String name, String... connections) {
        return glue("CreateJob", caller, "{\"Name\": \"" + name + "\", " + definition(connections) + "}");
    }

    private ValidatableResponse update(Map<String, String> caller, String... connections) {
        return glue("UpdateJob", caller, "{\"JobName\": \"" + job + "\", \"JobUpdate\": {" + definition(connections)
                + "}}");
    }

    private String template(String... connections) {
        return resource("AWS::Glue::Job", "\"Name\": \"" + job + "\", " + definition(connections));
    }

    private String definition(String... connections) {
        return """
                "Role": "%s", "Command": {"Name": "glueetl", "ScriptLocation": "s3://scripts/job.py"}%s"""
                .formatted(role, connections.length == 0 ? "" : ", \"Connections\": {\"Connections\": ["
                        + Arrays.stream(connections).map(name -> "\"" + name + "\"").collect(Collectors.joining(", "))
                        + "]}");
    }

    private static ValidatableResponse glue(String operation, Map<String, String> caller, String body) {
        return given().header("Authorization", caller.get("Authorization").replace("/cloudformation/", "/glue/"))
                .header("X-Amz-Target", "AWSGlue." + operation).contentType("application/x-amz-json-1.1").body(body)
                .post("/").then();
    }

    private static void assertDenied(ValidatableResponse response, String action) {
        response.statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("is not authorized to perform: " + action));
    }

    private static String on(String effect, String operator, String action, String key, String value) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"*","Condition":{"%s":{"%s":"%s"}}}"""
                .formatted(effect, action, operator, key, value);
    }
}
