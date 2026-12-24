package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Under IAM enforcement a user pool's SMS messages go out with the role its SMS configuration names: a message the
 * role may not send is not sent, and the request that caused it fails with the error Cognito gives for the role.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CognitoSmsRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String PASSWORD = "Perm1234!";
    private static final String NO_ACCESS = "InvalidSmsRoleAccessPolicyException";
    private static final String NO_TRUST = "InvalidSmsRoleTrustRelationshipException";
    private static final String IDENTITY = "arn:aws:sms-voice:us-east-1:" + ACCOUNT + ":phone-number/phone-";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    IamService iam;

    private String role;
    private String phone;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createRole() {
        role = EnforcementFixtures.uniqueName("cognito-sms");
        phone = "+1555" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);
        iam.createRole(role, "/", trust(""), null, 3600, null);
        cleanup.register(() -> {
            iam.deleteRolePolicy(role, "Sms");
            iam.deleteRole(role);
        });
    }

    @Test
    void aSignUpIsKeptOnlyWhenTheRoleMayPublishItsCode() {
        String poolId = pool(snsPath(""));
        String clientId = client(poolId);

        allow("sns:Subscribe", "*", "");
        refused(signUp(clientId, "alice"), NO_ACCESS);
        assertEquals(List.of(), regionsOfMessages());
        cognito("AdminGetUser", userOf(poolId, "alice")).statusCode(400)
                .body("__type", equalTo("UserNotFoundException"));

        allow("sns:Publish", "*", "");
        signUp(clientId, "alice").statusCode(200);
        assertEquals(List.of("us-east-1"), regionsOfMessages());
    }

    @Test
    void theRoleHasToTrustCognitoForTheUserPoolAndItsExternalId() {
        allow("sns:Publish", "*", "");
        String poolId = pool(snsPath(",\"ExternalId\":\"pool-one\""));
        String clientId = client(poolId);
        String poolArn = "arn:aws:cognito-idp:us-east-1:" + ACCOUNT + ":userpool/" + poolId;
        String condition = """
                ,"Condition":{"StringEquals":{"sts:ExternalId":"%s","aws:SourceAccount":"000000000000"},
                "ArnLike":{"aws:SourceArn":"%s"}}""";

        iam.updateAssumeRolePolicy(role, trust(condition.formatted("pool-two", poolArn)));
        refused(signUp(clientId, "alice"), NO_TRUST);
        iam.updateAssumeRolePolicy(role, trust(condition.formatted("pool-one", poolArn + "-other")));
        refused(signUp(clientId, "alice"), NO_TRUST);
        assertEquals(List.of(), regionsOfMessages());

        iam.updateAssumeRolePolicy(role, trust(condition.formatted("pool-one", poolArn)));
        signUp(clientId, "alice").statusCode(200);
        assertEquals(List.of("us-east-1"), regionsOfMessages());
    }

    @Test
    void aMessageIsAskedAndSentInTheRegionOfTheConfiguration() {
        String poolId = pool(snsPath(",\"SnsRegion\":\"eu-west-1\""));
        String clientId = client(poolId);
        String inRegion = ",\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"%s\"}}";

        allow("sns:Publish", "*", inRegion.formatted("us-east-1"));
        refused(signUp(clientId, "alice"), NO_ACCESS);

        allow("sns:Publish", "*", inRegion.formatted("eu-west-1"));
        signUp(clientId, "alice").statusCode(200);
        assertEquals(List.of("eu-west-1"), regionsOfMessages());
    }

    @Test
    void theDirectPathsRoleIsAskedForTheOriginationIdentity() {
        allow("sms-voice:SendTextMessage", IDENTITY + "one", "");
        refused(signUp(client(pool(directPath(",\"OriginationIdentity\":\"" + IDENTITY + "two\""))), "alice"),
                NO_ACCESS);
        refused(signUp(client(pool(directPath(""))), "alice"), NO_ACCESS);
        assertEquals(List.of(), regionsOfMessages());

        signUp(client(pool(directPath(",\"OriginationIdentity\":\"" + IDENTITY + "one\""))), "alice")
                .statusCode(200);
        assertEquals(List.of("us-east-1"), regionsOfMessages());

        // The Amazon SNS permission is not the direct path's.
        allow("sns:Publish", "*", "");
        refused(signUp(client(pool(directPath(""))), "bob"), NO_ACCESS);
    }

    @Test
    void everyRequestThatSendsAMessageAsksTheRole() {
        String poolId = pool(snsPath(""));
        String clientId = client(poolId);
        allow("sns:Publish", "*", "");
        signUp(clientId, "unconfirmed").statusCode(200);
        cognito("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"confirmed","MessageAction":"SUPPRESS","UserAttributes":[
                {"Name":"phone_number","Value":"%s"},{"Name":"phone_number_verified","Value":"true"}]}"""
                .formatted(poolId, phone)).statusCode(200);
        cognito("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"confirmed","Password":"%s","Permanent":true}"""
                .formatted(poolId, PASSWORD)).statusCode(200);
        cognito("SetUserPoolMfaConfig", """
                {"UserPoolId":"%s","MfaConfiguration":"ON","SmsMfaConfiguration":{%s}}"""
                .formatted(poolId, snsPath(""))).statusCode(200);
        int sent = regionsOfMessages().size();

        allow("sns:Subscribe", "*", "");
        refused(cognito("ResendConfirmationCode", """
                {"ClientId":"%s","Username":"unconfirmed"}""".formatted(clientId)), NO_ACCESS);
        refused(cognito("ForgotPassword", """
                {"ClientId":"%s","Username":"confirmed"}""".formatted(clientId)), NO_ACCESS);
        refused(cognito("InitiateAuth", """
                {"ClientId":"%s","AuthFlow":"USER_PASSWORD_AUTH",
                "AuthParameters":{"USERNAME":"confirmed","PASSWORD":"%s"}}""".formatted(clientId, PASSWORD)),
                NO_ACCESS);
        refused(cognito("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"invited","DesiredDeliveryMediums":["SMS"],
                "UserAttributes":[{"Name":"phone_number","Value":"%s"}]}""".formatted(poolId, phone)), NO_ACCESS);
        cognito("AdminGetUser", userOf(poolId, "invited")).statusCode(400)
                .body("__type", equalTo("UserNotFoundException"));
        refused(cognito("AdminResetUserPassword", userOf(poolId, "confirmed")), NO_ACCESS);
        assertEquals(sent, regionsOfMessages().size());
    }

    private static void refused(ValidatableResponse response, String errorCode) {
        response.statusCode(400).body("__type", equalTo(errorCode));
    }

    private String snsPath(String more) {
        return "\"SmsConfiguration\":{\"SnsCallerArn\":\"" + roleArn() + "\"" + more + "}";
    }

    private String directPath(String more) {
        return "\"SmsConfiguration\":{\"EumsSms\":{\"CallerArn\":\"" + roleArn() + "\"" + more + "}}";
    }

    private String roleArn() {
        return "arn:aws:iam::" + ACCOUNT + ":role/" + role;
    }

    private static String trust(String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"cognito-idp.amazonaws.com"},"Action":"sts:AssumeRole"%s}]}"""
                .formatted(condition);
    }

    private void allow(String action, String resource, String condition) {
        iam.putRolePolicy(role, "Sms", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"%s}]}"""
                .formatted(action, resource, condition));
    }

    private String pool(String smsConfiguration) {
        String poolId = cognito("CreateUserPool", """
                {"PoolName":"%s","AutoVerifiedAttributes":["phone_number"],%s}"""
                .formatted(role, smsConfiguration)).statusCode(200).extract().path("UserPool.Id");
        cleanup.register(() -> cognito("DeleteUserPool", "{\"UserPoolId\":\"" + poolId + "\"}").statusCode(200));
        return poolId;
    }

    private static String client(String poolId) {
        return cognito("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app","ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH"]}"""
                .formatted(poolId)).statusCode(200).extract().path("UserPoolClient.ClientId");
    }

    private ValidatableResponse signUp(String clientId, String username) {
        return cognito("SignUp", """
                {"ClientId":"%s","Username":"%s","Password":"%s",
                "UserAttributes":[{"Name":"phone_number","Value":"%s"}]}"""
                .formatted(clientId, username, PASSWORD, phone));
    }

    private static String userOf(String poolId, String username) {
        return "{\"UserPoolId\":\"" + poolId + "\",\"Username\":\"" + username + "\"}";
    }

    private static ValidatableResponse cognito(String operation, String body) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/").then();
    }

    /** The Region each message to the test's number was sent in, oldest first. */
    private List<String> regionsOfMessages() {
        JsonNode sent = JacksonConfig.jsonMapper().readTree(given().queryParam("phone", phone).get("/_aws/sns")
                .then().statusCode(200).extract().asString());
        return sent.path("messages").valueStream().map(message -> message.path("Region").asString()).toList();
    }
}
