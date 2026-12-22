package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A request a role sends is checked for the tagging action its tags need as the enforcement filter checks the same
 * request made directly: where that action is checked through another request's resource (API Gateway's v1 creates
 * need {@code apigateway:PUT} on the tags of what they make), there and nowhere else.
 */
class RequestChecksTaggedThroughTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The resources a request for {@code operation} is checked for {@code action} on, in order. */
    private static List<String> checkedFor(String action, String operation, String body) throws Exception {
        return RequestChecks.of(operation, MAPPER.readTree(body), "aws", "us-east-1", "000000000000", null).stream()
                .filter(check -> action.equals(check.action())).map(RequestChecks.Check::resource).toList();
    }

    @Test
    void aV1CreateCarryingTagsNeedsPutOnTheTagsOfWhatItMakesAndOnNothingElse() throws Exception {
        String tagsOfDomain = "arn:aws:apigateway:us-east-1::/tags/" + URLEncoder.encode(
                "arn:aws:apigateway:us-east-1::/domainnames/a.example.com", StandardCharsets.UTF_8);

        assertEquals(List.of(tagsOfDomain), checkedFor("apigateway:PUT", "apigateway:CreateDomainName",
                "{\"domainName\":\"a.example.com\",\"tags\":{\"team\":\"a\"}}"));
    }

    @Test
    void aV1CreateCarryingNoTagsNeedsNoPut() throws Exception {
        assertEquals(List.of(), checkedFor("apigateway:PUT", "apigateway:CreateDomainName",
                "{\"domainName\":\"a.example.com\"}"));
    }

    @Test
    void aV2CreateCarryingTagsNeedsNoPut() throws Exception {
        assertEquals(List.of(), checkedFor("apigateway:PUT", "apigateway:CreateApi",
                "{\"Name\":\"a\",\"ProtocolType\":\"HTTP\",\"Tags\":{\"team\":\"a\"}}"));
    }
}
