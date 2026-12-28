package io.floci.aws.services.cognito;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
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

    private static final String ACCOUNT = "000000000000";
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
                """
                {"response":{"userAttributes":{"email":"moved@example.com","email_verified":"true"}}}"""
                .getBytes(StandardCharsets.UTF_8), null, "request")).when(lambda)
                .invoke(anyString(), eq(functionArn), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void aRequestFailsWhileCognitoMayNotInvokeItsTrigger() {
        String poolId = pool("PreSignUp");

        notInvoked(adminCreateUser(poolId), "PreSignUp");

        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId) + "-sibling");
        notInvoked(adminCreateUser(poolId), "PreSignUp");
        ServiceInvokedFunctions.revoke(port, functionArn);

        ServiceInvokedFunctions.allow(port, functionArn, "apigateway.amazonaws.com", poolArn(poolId));
        notInvoked(adminCreateUser(poolId), "PreSignUp");
        ServiceInvokedFunctions.revoke(port, functionArn);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId));
        adminCreateUser(poolId).statusCode(200);
    }

    @Test
    void aConfirmedUserStaysConfirmedWhenThePostConfirmationTriggerMayNotBeInvoked() {
        String poolId = pool("PostConfirmation");
        String clientId = client(poolId);
        send("SignUp", signUp(clientId)).statusCode(200);

        notInvoked(send("AdminConfirmSignUp", user(poolId)), "PostConfirmation");

        send("AdminGetUser", user(poolId)).statusCode(200).body("UserStatus", equalTo("CONFIRMED"));
    }

    @Test
    void aCodeIsNotSentWhileTheCustomMessageTriggerMayNotBeInvoked() {
        String poolId = pool("CustomMessage");
        String clientId = client(poolId);

        notInvoked(send("SignUp", signUp(clientId)), "CustomMessage");
        send("AdminGetUser", user(poolId)).statusCode(200).body("UserStatus", equalTo("UNCONFIRMED"));
        notInvoked(send("ResendConfirmationCode", codeRequest(clientId)), "CustomMessage");
        send("AdminConfirmSignUp", user(poolId)).statusCode(200);
        send("AdminUpdateUserAttributes", """
                {"UserPoolId":"%s","Username":"alice","UserAttributes":[{"Name":"email_verified","Value":"true"}]}"""
                .formatted(poolId)).statusCode(200);
        notInvoked(send("ForgotPassword", codeRequest(clientId)), "CustomMessage");

        // The code of the refused request is withdrawn, so another may be asked for at once.
        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId));
        send("ForgotPassword", codeRequest(clientId)).statusCode(200);
    }

    @Test
    void aUserIsMigratedOnlyByAFunctionCognitoMayInvoke() {
        String poolId = pool("UserMigration");
        String signIn = """
                {"AuthFlow":"USER_PASSWORD_AUTH","ClientId":"%s","AuthParameters":{"USERNAME":"moved",
                "PASSWORD":"Perm1234!"}}""".formatted(client(poolId));

        send("InitiateAuth", signIn).statusCode(400);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId));
        send("InitiateAuth", signIn).statusCode(200).body("AuthenticationResult.AccessToken", notNullValue());
    }

    @Test
    void aForgottenPasswordMigratesAUserOnlyThroughAFunctionCognitoMayInvoke() {
        String poolId = pool("UserMigration");
        String clientId = client(poolId);

        send("ForgotPassword", codeRequest(clientId)).statusCode(400)
                .body("__type", equalTo("UserNotFoundException"))
                .body("message", equalTo("Exception migrating user in app client " + clientId));
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));
        send("AdminGetUser", user(poolId)).statusCode(400).body("__type", equalTo("UserNotFoundException"));

        ServiceInvokedFunctions.allow(port, functionArn, COGNITO, poolArn(poolId));
        send("ForgotPassword", codeRequest(clientId)).statusCode(200)
                .body("CodeDeliveryDetails.AttributeName", equalTo("email"))
                .body("CodeDeliveryDetails.DeliveryMedium", equalTo("EMAIL"))
                .body("CodeDeliveryDetails.Destination", equalTo("m***@e***"));
        send("AdminGetUser", user(poolId)).statusCode(200).body("UserStatus", equalTo("CONFIRMED"));
    }

    private static void notInvoked(ValidatableResponse response, String trigger) {
        response.statusCode(400)
                .body("__type", equalTo("UnexpectedLambdaException"))
                .body("message", equalTo(trigger + " invocation failed due to error AccessDeniedException."));
    }

    private String pool(String trigger) {
        String poolId = send("CreateUserPool", """
                {"PoolName":"trigger-permission","AutoVerifiedAttributes":["email"],"LambdaConfig":{"%s":"%s"}}"""
                .formatted(trigger, functionArn)).statusCode(200).extract().path("UserPool.Id");
        cleanup.register(() -> send("DeleteUserPool", "{\"UserPoolId\":\"" + poolId + "\"}").statusCode(200));
        return poolId;
    }

    private static String client(String poolId) {
        return send("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app","ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH",
                "ALLOW_REFRESH_TOKEN_AUTH"]}""".formatted(poolId)).statusCode(200)
                .extract().path("UserPoolClient.ClientId");
    }

    private static ValidatableResponse adminCreateUser(String poolId) {
        return send("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"alice","MessageAction":"SUPPRESS"}""".formatted(poolId));
    }

    private static String signUp(String clientId) {
        return """
                {"ClientId":"%s","Username":"alice","Password":"Perm1234!",
                "UserAttributes":[{"Name":"email","Value":"alice@example.com"}]}""".formatted(clientId);
    }

    private static String user(String poolId) {
        return "{\"UserPoolId\":\"" + poolId + "\",\"Username\":\"alice\"}";
    }

    private static String codeRequest(String clientId) {
        return "{\"ClientId\":\"" + clientId + "\",\"Username\":\"alice\"}";
    }

    private static String poolArn(String poolId) {
        return "arn:aws:cognito-idp:us-east-1:" + ACCOUNT + ":userpool/" + poolId;
    }

    private static ValidatableResponse send(String operation, String body) {
        return CognitoRequests.send(ACCOUNT, operation, body);
    }
}
