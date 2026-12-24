package io.floci.aws.services.configservice;

import io.floci.aws.testing.ConfigRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

/** Saved advanced queries, over the wire. */
@QuarkusTest
class ConfigStoredQueryIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aQueryKeepsWhatAnUpdateLeavesOutAndLosesItsTagsWithItsDelete() {
        String arn = put("lifecycle", "\"Expression\": \"SELECT resourceId\", \"Description\": \"old\"", "old")
                .statusCode(200).body("QueryArn", matchesPattern("arn:aws:config:us-east-1:000000000000:stored-query/"
                        + "lifecycle/query-[a-z0-9]+")).extract().path("QueryArn");
        put("lifecycle", "\"Expression\": \"SELECT resourceType\"", "new").statusCode(200)
                .body("QueryArn", equalTo(arn));
        get("lifecycle").statusCode(200).body("StoredQuery.Expression", equalTo("SELECT resourceType"))
                .body("StoredQuery.Description", equalTo("old")).body("StoredQuery.QueryArn", equalTo(arn))
                .body("StoredQuery.QueryId", equalTo(arn.substring(arn.lastIndexOf('/') + 1)));
        tags(arn).statusCode(200).body("Tags.Value", equalTo(List.of("old")));
        call("TagResource", "{\"ResourceArn\": \"" + arn + "\", \"Tags\": [{\"Key\": \"stage\", \"Value\": \"new\"}]}")
                .statusCode(200);
        tags(arn).body("Tags.Value", equalTo(List.of("new")));

        call("DeleteStoredQuery", "{\"QueryName\": \"lifecycle\"}").statusCode(200);
        missing(get("lifecycle"));
        missing(call("DeleteStoredQuery", "{\"QueryName\": \"lifecycle\"}"));
        missing(tags(arn));
        String again = put("lifecycle", "\"Expression\": \"SELECT resourceId\"", null).extract().path("QueryArn");
        tags(again).statusCode(200).body("Tags", hasSize(0));
    }

    @Test
    void queriesAreListedInPagesWithoutTheirExpressions() {
        for (String name : List.of("page-a", "page-b", "page-c")) {
            put(name, "\"Expression\": \"SELECT resourceId\"", null).statusCode(200);
        }
        call("ListStoredQueries", "{}").statusCode(200)
                .body("StoredQueryMetadata.QueryName", hasItems("page-a", "page-b", "page-c"))
                .body("StoredQueryMetadata[0]", not(hasKey("Expression")));
        String next = call("ListStoredQueries", "{\"MaxResults\": 1}").statusCode(200)
                .body("StoredQueryMetadata", hasSize(1)).body("NextToken", notNullValue()).extract()
                .path("NextToken");
        call("ListStoredQueries", "{\"MaxResults\": 1, \"NextToken\": \"" + next + "\"}").statusCode(200)
                .body("StoredQueryMetadata", hasSize(1));
        call("ListStoredQueries", "{\"NextToken\": \"x\"}").statusCode(400)
                .body("__type", equalTo("InvalidNextTokenException"));
    }

    @Test
    void anIdOrArnOfAnotherQueryAndANewQueryWithoutAnExpressionAreRefused() {
        String arn = put("given", "\"Expression\": \"SELECT resourceId\"", null).extract().path("QueryArn");
        put("other", "\"Expression\": \"SELECT resourceId\"", null).statusCode(200);
        put("other", "\"Expression\": \"SELECT 1\", \"QueryArn\": \"" + arn + "\"", null).statusCode(400)
                .body("__type", equalTo("ValidationException"));
        put("unknown", "\"Expression\": \"SELECT 1\", \"QueryId\": \"query-1\"", null).statusCode(400)
                .body("__type", equalTo("ValidationException"));
        put("unknown", "\"Description\": \"none\"", null).statusCode(400)
                .body("__type", equalTo("ValidationException"));
        get("other").body("StoredQuery.Expression", equalTo("SELECT resourceId"));
        missing(get("unknown"));
        put("given", "\"Expression\": \"SELECT 2\", \"QueryArn\": \"" + arn + "\"", null).statusCode(200);
    }

    private static ValidatableResponse put(String name, String members, String stage) {
        String tags = stage == null ? "" : ", \"Tags\": [{\"Key\": \"stage\", \"Value\": \"" + stage + "\"}]";
        return call("PutStoredQuery", "{\"StoredQuery\": {\"QueryName\": \"" + name + "\", " + members + "}" + tags
                + "}");
    }

    private static ValidatableResponse get(String name) {
        return call("GetStoredQuery", "{\"QueryName\": \"" + name + "\"}");
    }

    private static ValidatableResponse tags(String arn) {
        return call("ListTagsForResource", "{\"ResourceArn\": \"" + arn + "\"}");
    }

    private static void missing(ValidatableResponse response) {
        response.statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    private static ValidatableResponse call(String action, String body) {
        return ConfigRequests.call(action, body).then();
    }
}
