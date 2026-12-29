package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.ServiceInvokedFunctions;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * A stack's {@code AWS::SecretsManager::RotationSchedule} turns the rotation of a secret on, as far as the caller of
 * the stack operation may through Secrets Manager, which needs {@code lambda:InvokeFunction} on the function too.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRotationScheduleIntegrationTest extends CloudFormationEnforcementFixture {

    @InjectMock
    LambdaService lambda;

    private final String secret = "rotated-" + suffix;
    private final String function = "arn:aws:lambda:us-east-1:" + account + ":function:rotate-" + suffix;

    @BeforeEach
    void createSecret() {
        Mockito.when(lambda.getFunctionByArn(anyString())).thenReturn(new LambdaFunction());
        Mockito.when(lambda.policyStatements(any(), any(), any()))
                .thenReturn(ServiceInvokedFunctions.statements("secretsmanager.amazonaws.com"));
        InvokeResult succeeded = new InvokeResult();
        succeeded.setStatusCode(200);
        Mockito.when(lambda.invoke(any(), any(), any(), any())).thenReturn(succeeded);
        secrets("CreateSecret", "{\"Name\":\"" + secret + "\",\"SecretString\":\"v1\"}").statusCode(200);
        cleanup.register(() -> secrets("DeleteSecret", "{\"SecretId\":\"" + secret
                + "\",\"ForceDeleteWithoutRecovery\":true}"));
    }

    @Test
    void theDocumentedPermissionsTurnTheRotationOnAndOff() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("secretsmanager:RotateSecret",
                "secretsmanager:CancelRotateSecret"), invoke(function));

        deploy("CreateStack", caller, template(), "CREATE_COMPLETE");
        described().body("RotationEnabled", equalTo(true)).body("RotationLambdaARN", equalTo(function))
                .body("RotationRules.AutomaticallyAfterDays", equalTo(7));
        Mockito.verify(lambda, Mockito.timeout(10_000).atLeastOnce()).invoke(any(), eq(function), any(), any());

        deleteStack(caller);
        described().body("RotationEnabled", not(equalTo(true)));
    }

    @Test
    void aCallerWhoMayNotInvokeTheFunctionTurnsNoRotationOn() {
        assertCreateRefused(caller(STACKS_ONLY, allow("secretsmanager:*"), invoke(function + "-other")), template(),
                "lambda:InvokeFunction", function);

        described().body("RotationEnabled", not(equalTo(true)));
        Mockito.verify(lambda, Mockito.never()).invoke(any(), any(), any(), any());
    }

    @Test
    void aCallerWhoMayNotRotateTheSecretTurnsNoRotationOn() {
        assertCreateRefused(caller(STACKS_ONLY, allow("lambda:*")), template(), "secretsmanager:RotateSecret",
                ":secret:" + secret);

        described().body("RotationEnabled", not(equalTo(true)));
    }

    @Test
    void aScheduleIsCheckedWithItsFunctionAndWhetherItRotatesAtOnce() {
        Map<String, String> caller = caller(STACKS_ONLY, """
                {"Effect":"Allow","Action":"secretsmanager:RotateSecret","Resource":"*","Condition":{
                 "ArnEquals":{"secretsmanager:RotationLambdaARN":"%s"},
                 "Bool":{"secretsmanager:RotateImmediately":"false","secretsmanager:ModifyRotationRules":"true"}}}"""
                .formatted(function), invoke("*"));
        String later = template(",\"RotateImmediatelyOnUpdate\":false");

        assertCreateRefused(caller, template(",\"RotateImmediatelyOnUpdate\":true"), "secretsmanager:RotateSecret",
                ":secret:" + secret);
        deleteStack(root);
        assertCreateRefused(caller, later.replace(function, function + "-other"), "secretsmanager:RotateSecret",
                ":secret:" + secret);
        deleteStack(root);
        deploy("CreateStack", caller, later, "CREATE_COMPLETE");
        described().body("RotationEnabled", equalTo(true)).body("RotationLambdaARN", equalTo(function));
    }

    /** RotateSecret takes the role that rotates a secret held outside AWS, which a policy may name. */
    @Test
    void aScheduleIsCheckedWithTheRoleOfAnExternalSecret() {
        String role = "arn:aws:iam::" + account + ":role/external";
        String more = ",\"ExternalSecretRotationRoleArn\":\"%s\"";
        Map<String, String> caller = caller(STACKS_ONLY, """
                {"Effect":"Allow","Action":"secretsmanager:RotateSecret","Resource":"*","Condition":{
                 "ArnEquals":{"secretsmanager:ExternalSecretRotationRoleArn":"%s"}}}""".formatted(role),
                "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\"*\"}", invoke("*"));

        assertCreateRefused(caller, template(more.formatted(role + "-other")), "secretsmanager:RotateSecret",
                ":secret:" + secret);
        deleteStack(root);
        deploy("CreateStack", caller, template(more.formatted(role)), "CREATE_COMPLETE");
    }

    /** What the secret has now decides who may turn its rotation off: the function that rotates it. */
    @Test
    void aRotationIsTurnedOffOnlyWhereThePolicyNamesItsFunction() {
        String cancel = """
                {"Effect":"Allow","Action":"secretsmanager:CancelRotateSecret","Resource":"*","Condition":{
                 "StringEquals":{"secretsmanager:resource/AllowRotationLambdaArn":"%s"}}}""";
        deploy("CreateStack", caller(STACKS_ONLY, allow("secretsmanager:RotateSecret"), invoke(function)), template(),
                "CREATE_COMPLETE");

        cfn("DeleteStack", caller(STACKS_ONLY, cancel.formatted(function + "-other"))).when().post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: secretsmanager:CancelRotateSecret"));
        described().body("RotationEnabled", equalTo(true));

        deleteStack(caller(STACKS_ONLY, cancel.formatted(function)));
        described().body("RotationEnabled", not(equalTo(true)));
    }

    /** A secret no function rotates yet has no such key, whichever function the request gives it. */
    @Test
    void aPolicyNamingTheFunctionOfASecretTurnsNoFirstRotationOn() {
        assertCreateRefused(caller(STACKS_ONLY, """
                {"Effect":"Allow","Action":"secretsmanager:RotateSecret","Resource":"*","Condition":{
                 "StringEquals":{"secretsmanager:resource/AllowRotationLambdaArn":"%s"}}}""".formatted(function),
                invoke(function)), template(), "secretsmanager:RotateSecret", ":secret:" + secret);

        described().body("RotationEnabled", not(equalTo(true)));
    }

    private static String invoke(String functionArn) {
        return "{\"Effect\":\"Allow\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"" + functionArn + "\"}";
    }

    private String template() {
        return template("");
    }

    private String template(String more) {
        return resource("AWS::SecretsManager::RotationSchedule", "\"SecretId\":\"" + secret
                + "\",\"RotationLambdaARN\":\"" + function + "\",\"RotationRules\":{\"AutomaticallyAfterDays\":7}" + more);
    }

    private ValidatableResponse described() {
        return secrets("DescribeSecret", "{\"SecretId\":\"" + secret + "\"}").statusCode(200);
    }

    private ValidatableResponse secrets(String operation, String body) {
        return given().port(port()).header("Authorization", auth(account, "secretsmanager"))
                .header("X-Amz-Target", "secretsmanager." + operation).contentType("application/x-amz-json-1.1")
                .body(body).when().post("/").then();
    }
}
