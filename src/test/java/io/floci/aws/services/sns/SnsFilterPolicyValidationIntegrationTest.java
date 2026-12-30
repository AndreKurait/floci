package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.services.sns.SnsFilterPolicyFixtures.NESTED_OR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The answers are those of aws-emulator-evaluation-suite, by the names of its checks. */
@QuarkusTest
class SnsFilterPolicyValidationIntegrationTest {

    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:filter-policy-";
    private static final String STORED = "{\"price\":[{\"numeric\":[\">\",5]}]}";

    private SnsClient sns;
    private String topic;
    private String subscription;

    @BeforeEach
    void subscribeWithAValidPolicy() {
        sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1);
        topic = sns.createTopic(request -> request.name("filter-policy-" + UUID.randomUUID())).topicArn();
        subscription = subscribe("first", Map.of("FilterPolicy", STORED));
    }

    @AfterEach
    void deleteTopic() {
        sns.deleteTopic(request -> request.topicArn(topic));
        sns.close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            # filter-policy-unknown-operator-rejected
            {"price":[{"greater-than":5}]} | 28 | Unrecognized match type greater-than
            {"$and":[{"a":["1"]},{"b":["2"]}]} | 16 | Unrecognized match type a
            {"price":[{"numeric":["!=",5]}]} | 29 | Unrecognized numeric range operator: !=
            {"ip":[{"anything-but":{"cidr":"10.0.0.0/8"}}]} | 33 | Unsupported anything-but pattern: cidr
            {"coupon":[{"exists":"yes"}]} | 23 | exists match pattern must be either true or false.
            # numeric-range-filter-with-inverted-or-repeated-bounds-rejected
            {"weight":[{"numeric":[">",1,">=",5]}]} | 34 | Bad numeric range operator: >=
            # filter-policy-numeric-operator-non-numeric-operand-rejected
            {"price":[{"numeric":[">","abc"]}]} | 28 | Value of > must be numeric
            # subscription-filter-policy-update-and-validation
            {"event":"must-be-a-list"} | 11 | "event" must be an object or an array
            # or-with-a-single-branch-is-refused-and-two-branches-deliver-either
            {"$or":[{"tier":["gold"]}]} | 27 | There must have at least 2 Objects in $or relationship.
            # The reason of event-ruler, no check of the suite
            [] | 2 | Filter is not an object
            """)
    void anOperatorSnsDoesNotHaveIsRefusedWithItsPlace(String policy, int column, String reason) {
        assertRefused(policy.replace("\":", "\": "),
                reason + "\n at [Source: (String)\"" + policy + "\"; line: 1, column: " + column + "]");
    }

    /** snstrig-filter-policy-rejected-when-not-json */
    @Test
    void aPolicyThatIsNotJsonIsRefused() {
        assertRefused("{kind: order", "failed to parse JSON. Unexpected character ('k' (code 107)): was expecting"
                + " double-quote to start field name\n at [Source: REDACTED"
                + " (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 2]");
    }

    /** The case measured in the review of https://github.com/floci-io/floci/pull/11378. */
    @Test
    void anOrBehindADotIsAFieldAndItsClausesAreRules() {
        Map<String, String> attributes = Map.of("FilterPolicyScope", "MessageBody",
                "FilterPolicy", "{\"a.$or\":[{\"b\":[\"x\"]},{\"c\":[\"y\"]}]}");

        AwsServiceException refused = AwsSdkErrors.assertAwsError("InvalidParameter", 400,
                () -> subscribe("second", attributes));

        assertTrue(refused.awsErrorDetails().errorMessage().startsWith(
                "Invalid parameter: Attributes Reason: FilterPolicy: Unrecognized match type b\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"event\":[\"placed\",1,true,null],\"store\":[{\"prefix\":\"sea\"},{\"suffix\":\"-west-2\"}]}",
            "{\"tier\":[{\"anything-but\":\"free\"}],\"channel\":[{\"anything-but\":[\"fax\",\"pager\"]}]}",
            "{\"sku\":[{\"anything-but\":{\"prefix\":\"TEST-\"}}],\"b\":[{\"anything-but\":{\"wildcard\":\"*.b\"}}]}",
            "{\"price\":[{\"numeric\":[\">\",0,\"<=\",100]}],\"quantity\":[{\"numeric\":[\"=\",5]}]}",
            "{\"coupon\":[{\"exists\":false}],\"status\":[{\"equals-ignore-case\":\"PENDING\"}]}",
            "{\"ip\":[{\"cidr\":\"10.0.0.0/24\"}],\"host\":[{\"wildcard\":\"*.example.com\"}]}",
            "{\"host\":[{\"prefix\":{\"equals-ignore-case\":\"ABC\"}}],\"zone\":[{\"exactly\":\"north\"}]}",
            "{\"$or\":[{\"tier\":[\"gold\"]},{\"zone\":[\"north\"]}]}",
            "{\"$or\":[{\"prefix\":\"a\"}]}",
            "{\"$or\":[{\"a\":[1]},{\"b\":[2],\"$or\":[{\"c\":[3]},{\"d\":[4]}]}]}",
            "{}"})
    void aPolicyOfKnownOperatorsIsStored(String policy) {
        sns.setSubscriptionAttributes(request -> request.subscriptionArn(subscription)
                .attributeName("FilterPolicy").attributeValue(policy));

        assertEquals(policy, storedPolicy());
        subscribe("second", Map.of("FilterPolicy", policy));
    }

    /** The policy with an {@code $or} inside another one in the SNS guide. */
    @Test
    void anOrInsideAClauseDeliversItsAlternatives() {
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String queue = sqs.createQueue(request -> request.queueName("filter-policy-" + UUID.randomUUID()))
                    .queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queue)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            sns.subscribe(request -> request.topicArn(topic).protocol("sqs").endpoint(queueArn).attributes(Map.of(
                    "FilterPolicyScope", "MessageBody", "FilterPolicy", NESTED_OR, "RawMessageDelivery", "true")));
            String direct = "{\"source\":\"cloud\",\"metric\":\"cpu\"}";
            String nested = "{\"source\":\"cloud\",\"kind\":\"metric\",\"space\":\"two\"}";

            for (String body : List.of(direct, nested, "{\"source\":\"cloud\",\"space\":\"two\"}",
                    "{\"source\":\"other\",\"metric\":\"cpu\"}")) {
                sns.publish(request -> request.topicArn(topic).message(body));
            }

            assertEquals(Set.of(direct, nested), sqs.receiveMessage(request -> request.queueUrl(queue)
                    .maxNumberOfMessages(10).waitTimeSeconds(2)).messages().stream().map(Message::body)
                    .collect(Collectors.toSet()));
            sqs.deleteQueue(request -> request.queueUrl(queue));
        }
    }

    @Test
    void anEmptyPolicyTakesTheStoredOneAway() {
        sns.setSubscriptionAttributes(request -> request.subscriptionArn(subscription)
                .attributeName("FilterPolicy").attributeValue(""));

        assertNull(storedPolicy());
        subscribe("second", Map.of("FilterPolicy", ""));
    }

    private void assertRefused(String policy, String reason) {
        AwsSdkErrors.assertAwsError("InvalidParameter", 400, "Invalid parameter: FilterPolicy: " + reason,
                () -> sns.setSubscriptionAttributes(request -> request.subscriptionArn(subscription)
                        .attributeName("FilterPolicy").attributeValue(policy)));
        AwsSdkErrors.assertAwsError("InvalidParameter", 400,
                "Invalid parameter: Attributes Reason: FilterPolicy: " + reason,
                () -> subscribe("second", Map.of("FilterPolicy", policy)));

        assertEquals(STORED, storedPolicy());
        assertEquals(1, sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().size());
    }

    private String subscribe(String queue, Map<String, String> attributes) {
        return sns.subscribe(request -> request.topicArn(topic).protocol("sqs").endpoint(QUEUE + queue)
                .returnSubscriptionArn(true).attributes(new HashMap<>(attributes))).subscriptionArn();
    }

    private String storedPolicy() {
        return sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription))
                .attributes().get("FilterPolicy");
    }
}
