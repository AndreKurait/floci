package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a service answers a request that leaves out a member AWS requires, or gives it as null. The rows are in
 * {@code required-members}, one file per service named after its signing name: the request, as its path or its content
 * type's version and target, the body, the member, the error's code and its message. A member written with {@code []}
 * is a list, given with a null in it.
 */
@QuarkusTest
class RequiredMembersIntegrationTest {

    private static final Path ROWS = Path.of("src/test/resources/required-members");

    record Row(String service, String request, String body, String member, String code, String message) {
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    static List<Row> rows() throws IOException {
        try (Stream<Path> files = Files.list(ROWS)) {
            return files.sorted().flatMap(RequiredMembersIntegrationTest::read).toList();
        }
    }

    private static Stream<Row> read(Path file) {
        String service = file.getFileName().toString().replace(".tsv", "");
        try {
            return Files.readAllLines(file).stream().map(line -> line.split("\t", -1))
                    .map(cells -> new Row(service, cells[0], cells[1], cells[2], cells[3], cells[4]));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @ParameterizedTest
    @MethodSource("rows")
    void aRequestWithoutTheMemberIsRefused(Row row) {
        ObjectNode body = (ObjectNode) JacksonConfig.jsonMapper().readTree(row.body());
        if (row.member().endsWith("[]")) {
            body.putArray(row.member().replace("[]", "")).addNull();
            assertRefused(row, body);
            return;
        }
        body.remove(row.member());
        assertRefused(row, body);
        assertRefused(row, body.putNull(row.member()));
    }

    private static void assertRefused(Row row, ObjectNode body) {
        RequestSpecification request = given().body(body.toString())
                .header("Authorization", EnforcementFixtures.auth("000000000000", row.service()));
        String[] parts = row.request().split(" ");
        Response response = parts[0].startsWith("1.")
                ? request.contentType("application/x-amz-json-" + parts[0]).header("X-Amz-Target", parts[1]).post("/")
                : request.contentType("application/json").request(parts[0], parts[1]);
        JsonNode error = JacksonConfig.jsonMapper().readTree(response.asString());
        String type = error.has("__type") ? error.path("__type").asString() : response.header("x-amzn-ErrorType");
        String message = error.path(error.has("message") ? "message" : "Message").asString("");
        assertEquals(row.code() + ": " + row.message(), type + ": " + message, () -> "answer to " + body);
        assertEquals(400, response.statusCode());
    }
}
