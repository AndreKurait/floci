package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.StepFunctionsProxyTlsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** With TLS on, an integration reaches Floci's public port over {@code https}. */
@QuarkusTest
@TestProfile(StepFunctionsProxyTlsProfile.class)
class ApiGatewayFlociTlsBackendProxyHeadersTest extends ApiGatewayFlociBackendProxyHeadersTest {

    @ConfigProperty(name = "floci.port")
    int publicPort;

    @BeforeEach
    void usePublicPort() {
        RestAssured.port = publicPort;
    }

    @Override
    String flociScheme() {
        return "https";
    }

    /** That of this application names no address. */
    @Test
    void theCertificateHasToNameTheHost() {
        String target = "https://127.0.0.1:" + publicPort + "/execute-api/" + httpApi("target", "ANY", "http://127.0.0.1:1")
                + "/prod";

        given().when().get("/execute-api/" + httpApi("gateway", "GET", target) + "/prod/orders").then().statusCode(502)
                .body("message", containsString("No subject alternative names matching IP address"));
    }
}
