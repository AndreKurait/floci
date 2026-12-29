package io.floci.aws.services.lambda;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** The local proxy {@code /_api/{functionName}/{path}} runs a function for whoever may invoke it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaLocalProxyIamIntegrationTest {

    private static final String ACCOUNT = "741681410061";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anUnsignedRequestIsRefused() {
        given().get("/_api/orders/items").then().statusCode(403)
                .body("__type", equalTo("MissingAuthenticationTokenException"));
    }

    /** The function does not exist, so a caller let through is told so. */
    @Test
    void theCallerNeedsInvokeFunctionOnTheFunctionItNames() {
        String administrator = auth(ACCOUNT, REGION, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), administrator,
                "local-proxy");
        String caller = auth(user.accessKeyId(), REGION, "lambda");
        call(caller, "orders").statusCode(403).body("__type", equalTo("AccessDenied"));

        EnforcementFixtures.putUserPolicy(endpoint.getPort(), administrator, "local-proxy", "invoke", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction",
                "Resource":"arn:aws:lambda:%s:%s:function:orders"}]}""".formatted(REGION, ACCOUNT));

        call(caller, "orders").statusCode(404).body("message", containsString("orders"));
        call(caller, "orders:live").statusCode(403).body("__type", equalTo("AccessDenied"));
        call(caller, "payments").statusCode(403).body("__type", equalTo("AccessDenied"));
    }

    private static ValidatableResponse call(String authorization, String function) {
        return given().header("Authorization", authorization).get("/_api/" + function + "/items").then();
    }
}
