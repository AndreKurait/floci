package io.floci.aws.services.cognito;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ServiceInvokedFunctions;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Under IAM enforcement a trigger runs only when its function's policy lets Amazon Cognito invoke it for the pool. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CognitoTriggerPermissionIntegrationTest {

    private static final String COGNITO = "cognito-idp.amazonaws.com";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    LambdaService lambda;

    private int port;
    private String functionArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTheFunction() {
        port = RestAssured.port;
        functionArn = ServiceInvokedFunctions.create(cleanup, port, "cognito-trigger");
        doReturn(new InvokeResult(200, null,
                "{\"response\":{\"userAttributes\":{\"email\":\"moved@example.com\"}}}".getBytes(StandardCharsets.UTF_8),
                null, "request")).when(lambda).invoke(anyString(), eq(functionArn), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    @Test
    void aTriggerThatDecidesOnAUserRefusesTheRequestWhileItMayNotBeInvoked() {
        String poolId = pool("PreSignUp");

        createUser(poolId).statusCode(400).body("__type", equalTo("UnexpectedLambdaException"));

        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId) + "-sibling");
        createUser(poolId).statusCode(400).body("__type", equalTo("UnexpectedLambdaException"));
        ServiceInvokedFunctions.revoke(port, functionArn);

        ServiceInvokedFunctions.allow(port, functionArn, "apigateway.amazonaws.com", poolArn(poolId));
        createUser(poolId).statusCode(400).body("__type", equalTo("UnexpectedLambdaException"));
        ServiceInvokedFunctions.revoke(port, functionArn);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId));
        createUser(poolId).statusCode(200);
    }

    @Test
    void aUserIsMigratedOnlyByAFunctionCognitoMayInvoke() {
        String poolId = pool("UserMigration");
        String clientId = cognito("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app","ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH",
                "ALLOW_REFRESH_TOKEN_AUTH"]}""".formatted(poolId)).statusCode(200)
                .extract().path("UserPoolClient.ClientId");
        String signIn = """
                {"AuthFlow":"USER_PASSWORD_AUTH","ClientId":"%s","AuthParameters":{"USERNAME":"moved",
                "PASSWORD":"Perm1234!"}}""".formatted(clientId);

        cognito("InitiateAuth", signIn).statusCode(400);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId));
        cognito("InitiateAuth", signIn).statusCode(200).body("AuthenticationResult.AccessToken", notNullValue());
    }

    private String pool(String trigger) {
        String poolId = cognito("CreateUserPool", """
                {"PoolName":"trigger-permission","LambdaConfig":{"%s":"%s"}}""".formatted(trigger, functionArn))
                .statusCode(200).extract().path("UserPool.Id");
        cleanup.register(() -> cognito("DeleteUserPool", "{\"UserPoolId\":\"" + poolId + "\"}").statusCode(200));
        return poolId;
    }

    private static ValidatableResponse createUser(String poolId) {
        return cognito("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"alice","MessageAction":"SUPPRESS"}""".formatted(poolId));
    }

    private static String poolArn(String poolId) {
        return "arn:aws:cognito-idp:us-east-1:000000000000:userpool/" + poolId;
    }

    private static ValidatableResponse cognito(String operation, String body) {
        return given()
                .header("Authorization", EnforcementFixtures.auth("000000000000", "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/").then();
    }
}
