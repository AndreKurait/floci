package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** With one Runtime API port for all functions, each answers in turn: the idle container of the one before it makes room. */
@QuarkusTest
@TestProfile(LambdaFullPortRangeDockerIntegrationTest.OnePort.class)
class LambdaFullPortRangeDockerIntegrationTest {

    public static final class OnePort implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try (ServerSocket free = new ServerSocket(0)) {
                String port = Integer.toString(free.getLocalPort());
                return Map.of("floci.services.lambda.runtime-api-base-port", port,
                        "floci.services.lambda.runtime-api-max-port", port);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Inject
    DockerClient docker;

    @Test
    void functionsThatShareOnePortAnswerOneAfterTheOther() {
        DockerAvailability.assumeLinuxDocker(docker);
        List<String> functions = List.of("port-first", "port-second");
        try {
            for (String function : functions) {
                given()
                    .contentType("application/json")
                    .body("""
                        {"FunctionName": "%s", "Runtime": "nodejs20.x", "Role": "arn:aws:iam::000000000000:role/lambda-role",
                         "Handler": "index.handler", "Timeout": 20, "Code": {"ZipFile": "%s"}}
                        """.formatted(function, LambdaCodeFixtures.nodeJsZipBase64(
                                "exports.handler = async () => '" + function + "';")))
                .when()
                    .post("/2015-03-31/functions")
                .then()
                    .statusCode(201);
            }
            for (String function : List.of("port-first", "port-second", "port-first")) {
                given()
                    .body("{}")
                .when()
                    .post("/2015-03-31/functions/" + function + "/invocations")
                .then()
                    .statusCode(200)
                    .body(equalTo('"' + function + '"'));
            }
        } finally {
            functions.forEach(function -> given().when().delete("/2015-03-31/functions/" + function));
        }
    }
}
