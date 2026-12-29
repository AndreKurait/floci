package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.DescribeRuleResponse;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.PutRuleRequest;
import software.amazon.awssdk.services.eventbridge.model.ResourceNotFoundException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The lengths PutRule takes. A value that is too long is refused in the words AWS's evaluation suite records. */
@QuarkusTest
class EventBridgeRuleLengthsIntegrationTest {

    private static final String ACCOUNT = "799600000002";
    private static final String PATTERN = "{\"source\":[\"rule.lengths\"]}";
    private static final String RULE = "rule-lengths";
    private static final String OTHER_RULE = "rule-lengths-other";

    private EventBridgeClient client;

    @BeforeEach
    void createRule() {
        client = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
        client.putRule(request -> request.name(RULE).eventPattern(PATTERN).description("original"));
    }

    @AfterEach
    void deleteRules() {
        client.deleteRule(request -> request.name(RULE));
        client.deleteRule(request -> request.name(OTHER_RULE));
        client.close();
    }

    @ParameterizedTest
    @CsvSource({"scheduleExpression, 256", "description, 512", "roleArn, 1600"})
    void aMemberMayBeAsLongAsAwsAllows(String member, int limit) {
        String value = value(member, limit);

        client.putRule(with(member, value, RULE));

        assertEquals(value, stored(member));
        EventBridgeException refused = assertThrows(EventBridgeException.class,
                () -> client.putRule(with(member, value(member, limit + 1), RULE)));
        assertTooLong(refused, member, value(member, limit + 1), limit);
        assertEquals(value, stored(member));
        assertTooLong(assertThrows(EventBridgeException.class,
                () -> client.putRule(with(member, value(member, limit + 1), OTHER_RULE))), member,
                value(member, limit + 1), limit);
        assertThrows(ResourceNotFoundException.class, () -> client.describeRule(request -> request.name(OTHER_RULE)));
    }

    @Test
    void anEventPatternMayHave2048CharactersAndTheModelAllows4096() {
        String longest = value("eventPattern", 2048);

        client.putRule(with("eventPattern", longest, RULE));

        assertEquals(longest, stored("eventPattern"));
        EventBridgeException refused = assertThrows(EventBridgeException.class,
                () -> client.putRule(with("eventPattern", value("eventPattern", 4096), RULE)));
        assertEquals("InvalidEventPatternException", refused.awsErrorDetails().errorCode());
        assertEquals("Parameter EventPattern for rule " + RULE + " exceeds limit of 2048.",
                refused.awsErrorDetails().errorMessage());
        assertTooLong(assertThrows(EventBridgeException.class,
                () -> client.putRule(with("eventPattern", value("eventPattern", 4097), RULE))), "eventPattern",
                value("eventPattern", 4097), 4096);
        assertEquals(longest, stored("eventPattern"));
    }

    @Test
    void aRoleArnMayNotBeEmpty() {
        EventBridgeException refused = assertThrows(EventBridgeException.class,
                () -> client.putRule(with("roleArn", "", RULE)));

        assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
        assertEquals("1 validation error detected: Value '' at 'roleArn' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", refused.awsErrorDetails().errorMessage());
        assertEquals("original", stored("description"));
    }

    @Test
    void everyMemberThatIsTooLongIsNamed() {
        String description = value("description", 513);
        String roleArn = value("roleArn", 1601);

        EventBridgeException refused = assertThrows(EventBridgeException.class, () -> client.putRule(request -> request
                .name(RULE).eventPattern(PATTERN).description(description).roleArn(roleArn)));

        assertEquals("2 validation errors detected: " + tooLong("roleArn", roleArn, 1600) + "; "
                + tooLong("description", description, 512), refused.awsErrorDetails().errorMessage());
    }

    private static PutRuleRequest with(String member, String value, String rule) {
        PutRuleRequest.Builder request = PutRuleRequest.builder().name(rule).eventPattern(PATTERN);
        return switch (member) {
            case "scheduleExpression" -> request.scheduleExpression(value).build();
            case "eventPattern" -> request.eventPattern(value).build();
            case "description" -> request.description(value).build();
            case "roleArn" -> request.roleArn(value).build();
            default -> throw new IllegalArgumentException(member);
        };
    }

    private String stored(String member) {
        DescribeRuleResponse rule = client.describeRule(request -> request.name(RULE));
        return switch (member) {
            case "scheduleExpression" -> rule.scheduleExpression();
            case "eventPattern" -> rule.eventPattern();
            case "description" -> rule.description();
            case "roleArn" -> rule.roleArn();
            default -> throw new IllegalArgumentException(member);
        };
    }

    /** A valid value of the member that is {@code length} characters long. */
    private static String value(String member, int length) {
        return switch (member) {
            case "scheduleExpression" -> filled("rate(", ' ', "5 minutes)", length);
            case "eventPattern" -> filled("{\"source\":[\"", 's', "\"]}", length);
            case "description" -> filled("", 'd', "", length);
            case "roleArn" -> filled("arn:aws:iam::" + ACCOUNT + ":role/", 'r', "", length);
            default -> throw new IllegalArgumentException(member);
        };
    }

    private static String filled(String start, char filling, String end, int length) {
        return start + String.valueOf(filling).repeat(length - start.length() - end.length()) + end;
    }

    private static void assertTooLong(EventBridgeException refused, String member, String value, int limit) {
        assertEquals(400, refused.statusCode());
        assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
        assertEquals("1 validation error detected: " + tooLong(member, value, limit),
                refused.awsErrorDetails().errorMessage());
    }

    private static String tooLong(String member, String value, int limit) {
        return "Value '" + value + "' at '" + member + "' failed to satisfy constraint: "
                + "Member must have length less than or equal to " + limit;
    }
}
