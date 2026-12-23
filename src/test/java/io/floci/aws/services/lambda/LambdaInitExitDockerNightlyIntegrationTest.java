package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A real runtime that fails in its Init phase is started once more, and the caller gets the second start's answer. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class LambdaInitExitDockerNightlyIntegrationTest {

    private static final String FUNCTIONS = "/2015-03-31/functions";
    /** The first start creates a bucket and fails; the second one finds it. */
    private static final String SOURCE = """
            const { spawnSync } = require('child_process');
            const bucket = process.env.AWS_ENDPOINT_URL + '/%1$s';
            const first = spawnSync(process.execPath, ['-e', `fetch('${bucket}', { method: 'HEAD' }).then(async seen => {
              if (seen.status === 404) {
                await fetch('${bucket}', { method: 'PUT' });
                process.exit(7);
              }
            })`]);
            if (first.status === 7) {
              %2$s;
            }
            exports.handler = async () => 'answered by the second start';
            """;

    @Inject
    DockerClient docker;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** A runtime that is told about the error reports it to the Runtime API; one that just exits does not. */
    @ParameterizedTest
    @ValueSource(strings = {"process.exit(1)", "throw new Error('the first start fails')"})
    void aRuntimeThatFailsInItsInitPhaseIsStartedOnceMore(String failure) {
        assumeTrue(DockerAvailability.answers(docker), "Docker must be available for the function");
        String name = "init-exit-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> given().when().delete("/" + name).then().statusCode(204));
        cleanup.register(() -> given().when().delete(FUNCTIONS + "/" + name).then().statusCode(204));
        given()
            .contentType("application/json")
            .body("""
                {"FunctionName": "%s", "Runtime": "nodejs20.x", "Role": "arn:aws:iam::000000000000:role/lambda-role",
                 "Handler": "index.handler", "Timeout": 20, "Code": {"ZipFile": "%s"}}
                """.formatted(name, LambdaCodeFixtures.nodeJsZipBase64(SOURCE.formatted(name, failure))))
        .when()
            .post(FUNCTIONS)
        .then()
            .statusCode(201);

        given()
            .body("{}")
        .when()
            .post(FUNCTIONS + "/" + name + "/invocations")
        .then()
            .statusCode(200)
            .header("X-Amz-Function-Error", nullValue())
            .body(equalTo("\"answered by the second start\""));
    }
}
