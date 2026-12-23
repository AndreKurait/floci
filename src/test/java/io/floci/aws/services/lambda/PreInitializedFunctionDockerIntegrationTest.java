package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The configuration of the tests names the functions {@code ahead-of-calls-*}, so theirs start when they are deployed. */
@QuarkusTest
class PreInitializedFunctionDockerIntegrationTest {

    private static final String FUNCTIONS = "/2015-03-31/functions";
    private static final Duration START_LIMIT = Duration.ofMinutes(2);

    @Inject
    DockerClient docker;

    @Inject
    WarmPool pool;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theFirstCallAfterEachDeploymentFindsAnInitializedEnvironment() {
        DockerAvailability.assumeLinuxDocker(docker);
        String name = "ahead-of-calls-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> given().when().delete(FUNCTIONS + "/" + name).then().statusCode(204));
        given()
            .contentType("application/json")
            .body("""
                {"FunctionName": "%s", "Runtime": "nodejs20.x", "Role": "arn:aws:iam::000000000000:role/lambda-role",
                 "Handler": "index.handler", "Timeout": 20, "Code": {"ZipFile": "%s"}}
                """.formatted(name, code("created")))
        .when()
            .post(FUNCTIONS)
        .then()
            .statusCode(201);
        assertFirstCallFindsAnEnvironmentOf("created", name);

        given()
            .contentType("application/json")
            .body("{\"ZipFile\": \"%s\"}".formatted(code("updated")))
        .when()
            .put(FUNCTIONS + "/" + name + "/code")
        .then()
            .statusCode(200);
        assertFirstCallFindsAnEnvironmentOf("updated", name);
    }

    private void assertFirstCallFindsAnEnvironmentOf(String deployment, String name) {
        await().atMost(START_LIMIT).until(() -> pool.awaitsFirstCall(name));
        long called = System.currentTimeMillis();
        JsonPath answer = given()
            .body("{}")
        .when()
            .post(FUNCTIONS + "/" + name + "/invocations")
        .then()
            .statusCode(200)
            .header("X-Amz-Function-Error", nullValue())
            .extract().jsonPath();

        assertEquals(deployment, answer.getString("deployment"));
        assertEquals(1, answer.getInt("calls"));
        assertTrue(answer.getLong("initialized") <= called, () -> answer.prettify() + ", called at " + called);
    }

    private static String code(String deployment) {
        return LambdaCodeFixtures.nodeJsZipBase64("""
                const initialized = Date.now();
                let calls = 0;
                exports.handler = async () => ({ deployment: '%s', initialized, calls: ++calls });
                """.formatted(deployment));
    }
}
