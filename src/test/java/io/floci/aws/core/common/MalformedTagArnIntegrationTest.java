package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class MalformedTagArnIntegrationTest {

    @ParameterizedTest
    @CsvSource({"batch,/v1/tags", "kafka,/v1/tags", "eks,/tags", "controltower,/tags"})
    void aServiceWithARecordedAnswerGivesIt(String service, String path) {
        refused(service, path, "Invalid input resource arn: bad syntax");
    }

    @ParameterizedTest
    @CsvSource({"appsync,/v1/tags", "scheduler,/tags", "backup,/tags", "batch,/tags", ",/v1/tags", ",/tags"})
    void everyOtherRequestKeepsFlocisAnswer(String service, String path) {
        refused(service, path, "Invalid resource ARN: not-an-arn");
    }

    private static void refused(String service, String path, String message) {
        for (Response answer : List.of(
                request(service).get(path + "/not-an-arn"),
                request(service).contentType("application/json").body("{\"tags\":{\"k\":\"v\"}}")
                    .post(path + "/not-an-arn"),
                request(service).queryParam("tagKeys", "k").delete(path + "/not-an-arn"))) {
            answer.then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", equalTo(message));
        }
    }

    private static RequestSpecification request(String service) {
        return service == null ? given() : given().header("Authorization", auth("000000000000", service));
    }
}
