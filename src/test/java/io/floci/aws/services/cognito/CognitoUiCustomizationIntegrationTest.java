package io.floci.aws.services.cognito;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Base64;
import java.util.List;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SetUICustomization and GetUICustomization, the branding of the classic hosted UI. */
@QuarkusTest
class CognitoUiCustomizationIntegrationTest {

    private static final String RED = ".banner-customizable { background-color: red; }";
    private static final String BLUE = "/* the app's { */ .submitButton-customizable:hover, .label-customizable"
            + " { color: blue; }";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aClientWithoutBrandingHasThePools() throws Exception {
        String pool = cognitoJson("CreateUserPool", "{\"PoolName\": \"ui\"}").path("UserPool").path("Id").asString();
        String client = cognitoJson("CreateUserPoolClient", "{\"UserPoolId\": \"" + pool + "\", \"ClientName\": \"a\"}")
                .path("UserPoolClient").path("ClientId").asString();
        String ofPool = "{\"UserPoolId\": \"" + pool + "\"";
        String ofClient = ofPool + ", \"ClientId\": \"" + client + "\"";
        cognitoAction("SetUICustomization", ofPool + ", \"CSS\": \"" + RED + "\"}").then().statusCode(400)
                .body("__type", equalTo("InvalidParameterException")).body("message", containsString("domain"));
        cognitoJson("CreateUserPoolDomain", ofPool + ", \"Domain\": \"ui-" + System.nanoTime() + "\"}");
        assertEquals(0, customization("GetUICustomization", ofClient).size());

        JsonNode red = customization("SetUICustomization", ofPool + ", \"CSS\": \"" + RED + "\"");
        assertEquals("ALL", red.path("ClientId").asString());
        assertEquals(RED, red.path("CSS").asString());
        assertTrue(red.path("CSSVersion").asString().matches("[0-9]{14}"));
        assertEquals(red, customization("GetUICustomization", ofClient));

        JsonNode blue = customization("SetUICustomization", ofClient + ", \"CSS\": \"" + BLUE + "\", \"ImageFile\": \""
                + Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}) + "\"");
        assertEquals(client, blue.path("ClientId").asString());
        assertEquals(blue, customization("GetUICustomization", ofClient));
        assertEquals(red, customization("GetUICustomization", ofPool + ", \"ClientId\": \"ALL\""));

        for (String css : List.of("@import url(x.css);", ".other { color: red; }", "body { color: red; }",
                ".label-customizable { color: red;", "red")) {
            cognitoAction("SetUICustomization", ofClient + ", \"CSS\": \"" + css + "\"}").then().statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"));
        }
        cognitoAction("SetUICustomization", ofPool + ", \"ClientId\": \"none\"}").then().statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
        assertEquals(blue, customization("GetUICustomization", ofClient));

        customization("SetUICustomization", ofClient);
        assertEquals(red, customization("GetUICustomization", ofClient));
    }

    private static JsonNode customization(String action, String request) throws Exception {
        return cognitoJson(action, request + "}").path("UICustomization");
    }
}
