package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Calls that arrive while the only environment is busy, with a runtime that takes much longer to start than to answer.
 * The function reserves as much concurrency as there are calls at once, so that whatever counts besides them would
 * throttle one.
 */
@QuarkusTest
class LambdaFreedEnvironmentDockerIntegrationTest {

    private static final String FUNCTIONS = "/2015-03-31/functions";
    private static final int CALLS = 4;

    @Inject
    DockerClient docker;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void callsRunInTheEnvironmentThatBecomesFreeBeforeTheirOwnIsInitialized() throws Exception {
        DockerAvailability.assumeLinuxDocker(docker);
        String name = "freed-environment-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> given().when().delete(FUNCTIONS + "/" + name).then().statusCode(204));
        given()
            .contentType("application/json")
            .body("""
                {"FunctionName": "%s", "Runtime": "nodejs20.x", "Role": "arn:aws:iam::000000000000:role/lambda-role",
                 "Handler": "index.handler", "Timeout": 30, "Code": {"ZipFile": "%s"}}
                """.formatted(name, LambdaCodeFixtures.nodeJsZipBase64("""
                const environment = require('crypto').randomUUID();
                Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 8000);
                exports.handler = async () => {
                    await new Promise(answer => setTimeout(answer, 500));
                    return { environment };
                };
                """)))
        .when()
            .post(FUNCTIONS)
        .then()
            .statusCode(201);
        given()
            .contentType("application/json")
            .body("{\"ReservedConcurrentExecutions\": %d}".formatted(CALLS))
        .when()
            .put("/2017-10-31/functions/" + name + "/concurrency")
        .then()
            .statusCode(200);
        String first = environmentThatAnswers(name);

        // The second time, the environments that the first calls started are still initializing.
        for (int burst = 0; burst < 2; burst++) {
            List<Future<String>> calls = new ArrayList<>();
            try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < CALLS; i++) {
                    calls.add(callers.submit(() -> environmentThatAnswers(name)));
                }
                for (Future<String> call : calls) {
                    assertEquals(first, call.get());
                }
            }
        }
        // Those that Docker has not started yet count, too. A busy host takes longer for a start than these calls take.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertEquals(CALLS,
                docker.listContainersCmd().withShowAll(true).withNameFilter(List.of(name)).exec().size()));
    }

    private static String environmentThatAnswers(String name) {
        return given()
            .body("{}")
        .when()
            .post(FUNCTIONS + "/" + name + "/invocations")
        .then()
            .statusCode(200)
            .header("X-Amz-Function-Error", nullValue())
            .extract().jsonPath().getString("environment");
    }
}
