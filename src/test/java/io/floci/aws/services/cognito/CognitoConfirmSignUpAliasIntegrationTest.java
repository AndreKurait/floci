package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.SesMailbox;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.equalTo;

/** ConfirmSignUp reads {@code ForceAliasCreation}, without which it takes no alias of another user. */
@QuarkusTest
class CognitoConfirmSignUpAliasIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void confirmSignUpTakesAnAliasOnlyWithForceAliasCreation() throws Exception {
        String address = "alias-" + UUID.randomUUID() + "@example.com";
        String pool = cognitoJson("CreateUserPool", """
                {"PoolName":"confirm-alias","AliasAttributes":["email"],"AutoVerifiedAttributes":["email"]}
                """).path("UserPool").path("Id").asString();
        String client = cognitoJson("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"confirm-alias"}
                """.formatted(pool)).path("UserPoolClient").path("ClientId").asString();
        cognitoJson("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"bob","MessageAction":"SUPPRESS","UserAttributes":[
                 {"Name":"email","Value":"%s"},{"Name":"email_verified","Value":"true"}]}
                """.formatted(pool, address));
        cognitoJson("SignUp", """
                {"ClientId":"%s","Username":"carol","Password":"Perm1234!",
                 "UserAttributes":[{"Name":"email","Value":"%s"}]}
                """.formatted(client, address));
        String code = CognitoCodes.sixDigitCode(
                SesMailbox.messagesTo(address).get(0).path("Body").path("text_part").asString());

        cognitoAction("ConfirmSignUp", """
                {"ClientId":"%s","Username":"carol","ConfirmationCode":"%s"}
                """.formatted(client, code)).then().statusCode(400)
                .body("__type", equalTo("AliasExistsException"))
                .body("message", equalTo("User account already exists for the alias."));
        assertHolder(pool, address, "bob");

        cognitoJson("ConfirmSignUp", """
                {"ClientId":"%s","Username":"carol","ConfirmationCode":"%s","ForceAliasCreation":true}
                """.formatted(client, code));
        assertHolder(pool, address, "carol");
    }

    private static void assertHolder(String pool, String address, String username) {
        cognitoAction("AdminGetUser", """
                {"UserPoolId":"%s","Username":"%s"}
                """.formatted(pool, address)).then().statusCode(200).body("Username", equalTo(username));
    }
}
