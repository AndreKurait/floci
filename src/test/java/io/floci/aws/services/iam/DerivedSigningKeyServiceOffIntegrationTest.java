package io.floci.aws.services.iam;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A verifier outside Floci stands in for a service of Floci's that is switched off, and gets the derived keys of that
 * service's signing name. Floci answers no request signed for the name, so such a key opens nothing here.
 */
@QuarkusTest
@TestProfile(DerivedSigningKeyServiceOffIntegrationTest.OpenSearchOff.class)
class DerivedSigningKeyServiceOffIntegrationTest {

    public static class OpenSearchOff implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(DerivedSigningKeyIntegrationTest.enabledOverrides());
            overrides.put("floci.services.iam.derived-signing-keys.allowed-services", "es");
            overrides.put("floci.services.opensearch.enabled", "false");
            overrides.put("floci.auth.validate-signatures", "true");
            return overrides;
        }
    }

    @Inject
    DerivedSigningKeyEndpoint endpoint;

    /** A request with a good signature for {@code es}, as the holder of a derived key can make one. */
    private static ValidatableResponse signedForOpenSearch(String path, String body) {
        Map<String, String> headers = DerivedSigningKeyTestSigner.sign("localhost:" + RestAssured.port, path,
                body.getBytes(StandardCharsets.UTF_8), "test", "test", null, "us-east-1", "es", Instant.now());
        RequestSpecification request = given().config(RestAssuredConfig.config().encoderConfig(
                EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)))
                .contentType("application/json").body(body);
        headers.forEach((name, value) -> {
            if (!name.equalsIgnoreCase("Host") && !name.equalsIgnoreCase("Content-Type")) {
                request.header(name, value);
            }
        });
        return request.post(path).then().log().ifValidationFails();
    }

    @Test
    void theNameOfAServiceThatIsOffIsAccepted() {
        assertEquals(Set.of("es"), endpoint.settings().orElseThrow().services());
    }

    @Test
    void flociAnswersNothingThatIsSignedForTheName() {
        signedForOpenSearch("/2021-01-01/opensearch/domain", "{\"DomainName\":\"mine\"}").statusCode(400)
                .header("X-Amzn-Errortype", equalTo("ServiceNotAvailableException"));
        signedForOpenSearch("/some-bucket?delete", "{}").statusCode(400)
                .body(containsString("AuthorizationHeaderMalformed"));
    }
}
