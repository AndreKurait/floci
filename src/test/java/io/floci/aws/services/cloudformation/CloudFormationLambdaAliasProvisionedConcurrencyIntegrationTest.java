package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.ProvisionedConcurrencyPool;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An {@code AWS::Lambda::Alias} that declares {@code ProvisionedConcurrencyConfig} allocates
 * provisioned concurrency on the alias, resizes it when the value changes and removes it when the
 * property leaves the template. The pool is mocked: allocating real environments needs Docker, and
 * the pool's own behaviour is covered by the Lambda tests.
 */
@QuarkusTest
class CloudFormationLambdaAliasProvisionedConcurrencyIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261210/us-east-1/cloudformation/aws4_request";
    private static final String ACCOUNT = "000000000000";

    private static final String TEMPLATE = """
        {%s
          "Resources": {
            "Role": {
              "Type": "AWS::IAM::Role",
              "Properties": {
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }
            },
            "Fn": {
              "Type": "AWS::Lambda::Function",
              "Properties": {
                "FunctionName": "%s",
                "Runtime": "python3.12",
                "Handler": "index.handler",
                "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                "Code": {"ZipFile": "def handler(e, c): return 'ok'"}
              }
            },
            "Ver": {
              "Type": "AWS::Lambda::Version",
              "Properties": {"FunctionName": {"Ref": "Fn"}}
            },
            "Live": {
              "Type": "AWS::Lambda::Alias",
              "Properties": {
                "FunctionName": {"Ref": "Fn"},
                "FunctionVersion": {"Fn::GetAtt": ["Ver", "Version"]},
                "Name": "live"%s
              }
            }%s
          }
        }
        """;

    private static final String SAM_TEMPLATE = """
        Transform: AWS::Serverless-2016-10-31
        Resources:
          Fn:
            Type: AWS::Serverless::Function
            Properties:
              FunctionName: %s
              Handler: index.handler
              Runtime: nodejs20.x
              AutoPublishAlias: live
              ProvisionedConcurrencyConfig:
                ProvisionedConcurrentExecutions: 1
              InlineCode: exports.handler = async () => 'ok';
        """;

    private static final String CONDITION = """

          "Parameters": {"Provision": {"Type": "String", "Default": "yes"}},
          "Conditions": {"Provisioned": {"Fn::Equals": [{"Ref": "Provision"}, "yes"]}},""";

    @InjectMock
    ProvisionedConcurrencyPool pool;

    private final Map<List<String>, Integer> requestedAllocations = new ConcurrentHashMap<>();

    @BeforeEach
    void allocationsBecomeReady() {
        requestedAllocations.clear();
        when(pool.put(anyString(), anyString(), anyString(), anyInt(), anyString())).thenAnswer(call -> {
            List<String> key = List.of(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(4));
            int requested = call.getArgument(3);
            requestedAllocations.put(key, requested);
            return new ProvisionedConcurrencyPool.Status(requested, 0, 0, "IN_PROGRESS", null,
                    "2026-12-10T00:00:00Z");
        });
        when(pool.get(anyString(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            List<String> key = List.of(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
            Integer requested = requestedAllocations.get(key);
            if (requested == null) {
                throw new AwsException("ProvisionedConcurrencyConfigNotFoundException",
                        "No Provisioned Concurrency Config found for this function", 404);
            }
            return new ProvisionedConcurrencyPool.Status(requested, requested, requested, "READY", null,
                    "2026-12-10T00:00:00Z");
        });
        doAnswer(call -> {
            List<String> key = List.of(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
            requestedAllocations.remove(key);
            return null;
        }).when(pool).delete(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aliasAllocatesResizesAndRemovesProvisionedConcurrency() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-alias-pc-" + suffix;
        String fn = "alias-pc-fn-" + suffix;
        cloudFormation(stack, "CreateStack", template(fn, provisioned(2)));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        verify(pool).put("us-east-1", fn, "live", 2, ACCOUNT);

        cloudFormation(stack, "UpdateStack", template(fn, provisioned(3)));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        verify(pool).put("us-east-1", fn, "live", 3, ACCOUNT);
        verify(pool, never()).delete(anyString(), eq(fn), anyString(), anyString());

        cloudFormation(stack, "UpdateStack", template(fn, ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        verify(pool).delete("us-east-1", fn, "live", ACCOUNT);

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void versionAppliesItsProvisionedConcurrencyAndRuntimePolicyToThePublishedVersion() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-version-pc-" + suffix;
        String fn = "version-pc-fn-" + suffix;
        String template = template(fn, "").replace("\"Properties\": {\"FunctionName\": {\"Ref\": \"Fn\"}}",
                "\"Properties\": {\"FunctionName\": {\"Ref\": \"Fn\"},"
                        + " \"ProvisionedConcurrencyConfig\": {\"ProvisionedConcurrentExecutions\": 2},"
                        + " \"RuntimePolicy\": {\"UpdateRuntimeOn\": \"FunctionUpdate\"}}");

        cloudFormation(stack, "CreateStack", template);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        verify(pool).put("us-east-1", fn, "1", 2, ACCOUNT);
        given().when().get("/2021-07-20/functions/" + fn + "/runtime-management-config?Qualifier=1")
                .then().statusCode(200)
                .body("UpdateRuntimeOn", equalTo("FunctionUpdate"))
                .body("FunctionArn", endsWith(":function:" + fn + ":1"));
        given().when().get("/2021-07-20/functions/" + fn + "/runtime-management-config")
                .then().statusCode(200)
                .body("UpdateRuntimeOn", equalTo("Auto"));

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void aliasWithoutTheConfigurationLeavesProvisionedConcurrencyAlone() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-alias-no-pc-" + suffix;
        String fn = "alias-no-pc-fn-" + suffix;

        cloudFormation(stack, "CreateStack", template(fn, ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        cloudFormation(stack, "UpdateStack", template(fn, "").replace("python3.12", "python3.13"));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());

        verify(pool, never()).put(anyString(), eq(fn), anyString(), anyInt(), anyString());
        verify(pool, never()).delete(anyString(), eq(fn), anyString(), anyString());

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void conditionalConfigurationFollowsTheChosenBranch() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-alias-pc-if-" + suffix;
        String fn = "alias-pc-if-fn-" + suffix;
        String template = TEMPLATE.formatted(CONDITION, fn, ",\n\"ProvisionedConcurrencyConfig\": {\"Fn::If\": "
                + "[\"Provisioned\", {\"ProvisionedConcurrentExecutions\": 1}, {\"Ref\": \"AWS::NoValue\"}]}", "");

        cloudFormation(stack, "CreateStack", template, "no");
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        verify(pool, never()).put(anyString(), eq(fn), anyString(), anyInt(), anyString());

        cloudFormation(stack, "UpdateStack", template, "yes");
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        verify(pool).put("us-east-1", fn, "live", 1, ACCOUNT);

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void samAutoPublishAliasCarriesTheConfigurationToTheAlias() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "sam-alias-pc-" + suffix;
        String fn = "sam-alias-pc-fn-" + suffix;

        cloudFormation(stack, "CreateStack", SAM_TEMPLATE.formatted(fn));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
        verify(pool).put("us-east-1", fn, "live", 1, ACCOUNT);

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void aRefusedAllocationFailsTheAliasAndRollsItBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-alias-pc-fail-" + suffix;
        String fn = "alias-pc-fail-fn-" + suffix;
        when(pool.put(anyString(), eq(fn), anyString(), anyInt(), anyString()))
                .thenThrow(new AwsException("InvalidParameterValueException",
                        "Requested provisioned concurrency exceeds the configured local warm-pool capacity", 400));

        cloudFormation(stack, "CreateStack", template(fn, provisioned(50)));
        CfnStackWaits.StackState outcome = CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
        assertEquals("ROLLBACK_COMPLETE", outcome.status());
        assertThat(CfnStackWaits.failedResourceReason(stack, CFN_AUTH), containsString("warm-pool capacity"));
        given().when().get("/2015-03-31/functions/" + fn + "/aliases/live").then().statusCode(404);

        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static String template(String fn, String aliasProperties) {
        return TEMPLATE.formatted("", fn, aliasProperties, "");
    }

    private static String provisioned(int executions) {
        return ",\n\"ProvisionedConcurrencyConfig\": {\"ProvisionedConcurrentExecutions\": " + executions + "}";
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAllocationThatFailsToInitializeFollowsTheStackRollbackPolicy(boolean disableRollback) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-alias-pc-init-" + suffix;
        String fn = "alias-pc-init-fn-" + suffix;
        when(pool.put(anyString(), eq(fn), anyString(), anyInt(), anyString()))
                .thenReturn(new ProvisionedConcurrencyPool.Status(1, 0, 0, "IN_PROGRESS", null,
                        "2026-12-10T00:00:00Z"));
        when(pool.get(anyString(), eq(fn), anyString(), anyString()))
                .thenReturn(new ProvisionedConcurrencyPool.Status(1, 0, 0, "FAILED",
                        "Runtime exited with error: exit status 1", "2026-12-10T00:00:00Z"));

        cloudFormation(stack, "CreateStack", template(fn, provisioned(1)), null, disableRollback);
        try {
            assertEquals(disableRollback ? "CREATE_FAILED" : "ROLLBACK_COMPLETE",
                    CfnStackWaits.awaitTerminal(stack, CFN_AUTH).status());
            assertThat(CfnStackWaits.failedResourceReason(stack, CFN_AUTH),
                    containsString("Runtime exited with error: exit status 1"));
            if (disableRollback) {
                given().when().get("/2015-03-31/functions/" + fn + "/aliases/live").then().statusCode(200)
                        .body("FunctionVersion", equalTo("1"));
            } else {
                given().when().get("/2015-03-31/functions/" + fn + "/aliases/live").then().statusCode(404);
            }
        } finally {
            CfnStackWaits.deleteStack(stack, CFN_AUTH);
            CfnStackWaits.awaitStackDeleted(stack);
        }
        given().when().get("/2015-03-31/functions/" + fn + "/aliases/live").then().statusCode(404);
    }

    private static void cloudFormation(String stack, String action, String templateBody) {
        cloudFormation(stack, action, templateBody, null);
    }

    private static void cloudFormation(String stack, String action, String templateBody, String provision) {
        cloudFormation(stack, action, templateBody, provision, false);
    }

    private static void cloudFormation(String stack, String action, String templateBody, String provision,
                                       boolean disableRollback) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack)
            .formParam("Capabilities.member.1", "CAPABILITY_IAM");
        if (templateBody != null) {
            request.formParam("TemplateBody", templateBody);
        }
        if (disableRollback) {
            request.formParam("DisableRollback", true);
        }
        if (provision != null) {
            request.formParam("Parameters.member.1.ParameterKey", "Provision");
            request.formParam("Parameters.member.1.ParameterValue", provision);
        }
        request.when().post("/").then().statusCode(200);
    }
}
