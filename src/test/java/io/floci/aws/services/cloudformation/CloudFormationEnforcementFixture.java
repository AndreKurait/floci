package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** One stack in an account of its own, deployed by callers whose rights a test chooses, with IAM enforcement on. */
abstract class CloudFormationEnforcementFixture {

    static final String STACKS_ONLY = statement("Allow", "cloudformation:*", "*");
    static final String NOTHING = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    static final String TRUST_EC2 = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
    static final String TRUST_CLOUDFORMATION = TRUST_EC2.replace("ec2.", "cloudformation.");
    private static final AtomicLong ACCOUNTS = new AtomicLong(868700000000L);

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    final String account;
    final String suffix = Long.toString(System.nanoTime(), 36);
    final String stack = "cfn-iam-" + suffix;
    final Map<String, String> root;

    CloudFormationEnforcementFixture() {
        this(Long.toString(ACCOUNTS.incrementAndGet()));
    }

    /** For what one {@code account} alone has, such as the organization instance of IAM Identity Center. */
    CloudFormationEnforcementFixture(String account) {
        this.account = account;
        this.root = Map.of("Authorization", auth(account, "cloudformation"));
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    int port() {
        return baseUri.getPort();
    }

    ValidatableResponse iam(String action, String... parameters) {
        return EnforcementFixtures.query(port(), auth(account, "iam"), action, parameters);
    }

    static String allow(String... actions) {
        return "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"Action\":["
                + Arrays.stream(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(",")) + "]}";
    }

    /** The headers of a user of the account who may do what the statements say. */
    Map<String, String> caller(String... statements) {
        return user(EnforcementFixtures.uniqueName("caller-"), statements);
    }

    Map<String, String> user(String name, String... statements) {
        String key = EnforcementFixtures.createUser(cleanup, port(), auth(account, "iam"), name).accessKeyId();
        EnforcementFixtures.putUserPolicy(port(), auth(account, "iam"), name, "inline",
                policyOf(String.join(",", statements)));
        return Map.of("Authorization", auth(key, "cloudformation"));
    }

    String serviceRole(String name, String statements) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", name + "-" + suffix, TRUST_CLOUDFORMATION,
                policyOf(statements));
    }

    /** {@code template} with a parameter {@code Source}, whose attribute {@code Value} its resources can read. */
    static String withSource(String template, String value) {
        return template.replaceFirst("\"Resources\":\\{", Matcher.quoteReplacement("\"Resources\":{\"Source\":{\"Type\":"
                + "\"AWS::SSM::Parameter\",\"Properties\":{\"Type\":\"String\",\"Value\":\""
                + value.replace("\"", "\\\"") + "\"}},"));
    }

    static String resource(String type, String properties) {
        return "{\"Resources\":{\"Resource\":{\"Type\":\"" + type + "\",\"Properties\":{" + properties + "}}}}";
    }

    RequestSpecification cfn(String action, Map<String, String> caller) {
        return CfnRequests.cfn(action, stack).headers(caller);
    }

    void createAs(Map<String, String> caller, String template, String roleArn) {
        send("CreateStack", caller, template, roleArn);
    }

    void send(String action, Map<String, String> caller, String template, String roleArn) {
        RequestSpecification request = cfn(action, caller).formParam("TemplateBody", template)
                .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM");
        if (roleArn != null) {
            request.formParam("RoleARN", roleArn);
        }
        request.when().post("/").then().statusCode(200);
        if ("CreateStack".equals(action)) {
            cleanup.register(() -> CfnRequests.cfn("DeleteStack", stack).headers(root).when().post("/"));
        }
    }

    String terminal() {
        return CfnStackWaits.awaitTerminal(stack, root.get("Authorization")).status();
    }

    void deploy(String action, Map<String, String> caller, String template, String expectedStatus) {
        send(action, caller, template, null);
        CfnStackWaits.awaitStatus(stack, expectedStatus, root.get("Authorization"));
    }

    /** Updates the stack for the root, whose own right decides nothing: the stack acts as the service role. */
    void updateAs(String roleArn, String template, String expectedStatus) {
        send("UpdateStack", root, template, roleArn);
        CfnStackWaits.awaitStatus(stack, expectedStatus, root.get("Authorization"));
    }

    void deleteStack(Map<String, String> caller) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack, root.get("Authorization"));
    }

    /** Every event of the stack, delete and rollback failures included. */
    String stackEvents() {
        return CfnRequests.cfn("DescribeStackEvents", stack).headers(root).when().post("/").then().statusCode(200)
                .extract().asString();
    }

    /** {@code template} with a topic made after the resource {@code logicalId}, which no caller here may make. */
    static String failingAfter(String logicalId, String template) {
        return template.replaceFirst("\"Resources\": ?\\{", "\"Resources\": {\"Later\": {\"Type\": "
                + "\"AWS::SNS::Topic\", \"DependsOn\": \"" + logicalId + "\"}, ");
    }

    void assertUndoRefused(Map<String, String> caller, String template, String action) {
        assertUndoRefused(caller, "Resource", template, action);
    }

    /** The update changes the resource {@code logicalId}, a later one fails it, and it may not be undone. */
    void assertUndoRefused(Map<String, String> caller, String logicalId, String template, String action) {
        send("UpdateStack", caller, failingAfter(logicalId, template), null);
        String status = terminal();
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: sns:CreateTopic"));
        assertEquals("UPDATE_ROLLBACK_FAILED", status);
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }

    void continueRollback(Map<String, String> caller, String expectedStatus) {
        CfnStackWaits.continueUpdateRollback(stack, caller.get("Authorization"));
        CfnStackWaits.awaitStatus(stack, expectedStatus, root.get("Authorization"));
    }

    void assertCreateRefused(Map<String, String> caller, String template, String action, String part) {
        createAs(caller, template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        String reason = CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
        assertThat(reason, containsString("is not authorized to perform: " + action));
        assertThat(reason, containsString(part));
    }

    /** As {@link #assertCreateRefused}, for a resource made before {@code action}, which its caller may not delete. */
    void assertCreateRefusedAndKept(Map<String, String> caller, String template, String action, String delete) {
        createAs(caller, template, null);
        assertEquals("ROLLBACK_FAILED", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + delete));
    }
}
