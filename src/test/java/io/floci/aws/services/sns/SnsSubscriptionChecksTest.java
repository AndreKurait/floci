package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** The texts are those AWS answered when the same requests were sent to it. */
class SnsSubscriptionChecksTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String TOPIC = "arn:aws:sns:us-east-1:123456789012:orders";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:123456789012:orders";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:123456789012:function:orders";
    private static final String NOT_NUMERIC = "{\"price\":[{\"numeric\":[\">\",\"abc\"]}]}";
    private static final String NOT_NUMERIC_TEXT = "FilterPolicy: Value of > must be numeric\n at [Source: (String)\""
            + NOT_NUMERIC + "\"; line: 1, column: 28]";

    private final InMemoryStorage<String, Subscription> subscriptions = new InMemoryStorage<>();
    private SnsService service;

    @BeforeEach
    void setUp() {
        service = new SnsService(new AccountAwareStorageBackend<Topic>(new InMemoryStorage<>(), null, ACCOUNT),
                subscriptions, new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT),
                mock(SqsService.class), mock(LambdaService.class), allowServiceCalls(),
                AllowingAuthorizers::allowQueueKeys);
        service.createTopic("orders", Map.of(), Map.of(), REGION);
    }

    @Test
    void aSubscriptionWithoutAKnownProtocolOrItsEndpointIsRefused() {
        assertRefused("ValidationError", "1 validation error detected: Value null at 'protocol' failed to satisfy"
                + " constraint: Member must not be null", null, QUEUE, Map.of());
        assertRefused("Amazon SNS does not support this protocol string: carrierpigeon", "carrierpigeon", "nest-42",
                Map.of());
        assertRefused("Endpoint", "sqs", null, Map.of());
        assertRefused("Lambda endpoint ARN", "lambda", "orders", Map.of());

        assertEquals(List.of(), service.listSubscriptions(REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "https", "email", "email-json", "sms", "application"})
    void everyOtherProtocolGoesOnBeingTaken(String protocol) {
        String endpoint = protocol.startsWith("http") ? protocol + "://example.com/orders" : "orders@example.com";

        assertEquals(protocol, service.subscribe(TOPIC, protocol, endpoint, REGION, Map.of()).getProtocol());
    }

    @Test
    void aProtocolInOtherLettersIsKeptInLowerCase() {
        Subscription made = service.subscribe(TOPIC, "SQS", QUEUE, REGION, Map.of());

        assertEquals("sqs", made.getProtocol());
        assertEquals(made.getSubscriptionArn(),
                service.subscribe(TOPIC, "sqs", QUEUE, REGION, Map.of()).getSubscriptionArn());
    }

    @Test
    void rawDeliveryIsTrueOrFalseAndNotForLambda() {
        assertRefused("Attributes Reason: RawMessageDelivery: Invalid value [sideways]. Must be true or false.",
                "sqs", QUEUE, Map.of("RawMessageDelivery", "sideways"));
        assertRefused("Attributes Reason: Delivery protocol [lambda] does not support raw message delivery.",
                "lambda", FUNCTION, Map.of("RawMessageDelivery", "true"));

        String function = service.subscribe(TOPIC, "lambda", FUNCTION, REGION, Map.of("RawMessageDelivery", "false"))
                .getSubscriptionArn();
        assertRefusedLater("Delivery protocol [lambda] does not support raw message delivery.", function,
                "RawMessageDelivery", "true");
        String queue = service.subscribe(TOPIC, "sqs", QUEUE, REGION, Map.of("RawMessageDelivery", "true"))
                .getSubscriptionArn();
        assertRefusedLater("RawMessageDelivery: Invalid value [sideways]. Must be true or false.", queue,
                "RawMessageDelivery", "sideways");
        assertEquals("true", service.getSubscriptionAttributes(queue, REGION).get("RawMessageDelivery"));
    }

    @Test
    void aFilterPolicyIsJsonAndComparesNumbers() {
        assertRefused("Attributes Reason: " + NOT_NUMERIC_TEXT, "sqs", QUEUE, Map.of("FilterPolicy", NOT_NUMERIC));

        String queue = service.subscribe(TOPIC, "sqs", QUEUE, REGION,
                Map.of("FilterPolicy", "{\"store\":[\"a\"]}")).getSubscriptionArn();
        assertRefusedLater(NOT_NUMERIC_TEXT, queue, "FilterPolicy", NOT_NUMERIC);
        assertRefusedLater("FilterPolicy: failed to parse JSON. Unrecognized token 'not': was expecting (JSON String,"
                        + " Number, Array, Object or token 'null', 'true' or 'false')\n at [Source: REDACTED"
                        + " (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 1]", queue,
                "FilterPolicy", "not-json");
        assertEquals("{\"store\":[\"a\"]}", service.getSubscriptionAttributes(queue, REGION).get("FilterPolicy"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"price\":[{\"numeric\":[\"=\",301.5]}]}",
            "{\"price\":[{\"numeric\":[\">\",0,\"<=\",150]},\"n/a\"]}",
            "{\"numeric\":[\">\",\"abc\"]}",
            "{\"numeric\":{\"numeric\":[\">\",\"abc\"]}}",
            "{\"price\":[{\"numeric\":\"x\"}]}",
            "{\"price\":[{\"numeric\":[]}]}",
            "{\"price\":[{\"numeric\":[{\"a\":[1]},\">\",1]}]}",
            "{\"price\":[{\"anything-but\":[\">\",\"abc\"]}]}",
            "{}", ""})
    void everyOtherFilterPolicyIsTaken(String policy) {
        String queue = service.subscribe(TOPIC, "sqs", QUEUE, REGION, Map.of()).getSubscriptionArn();

        assertDoesNotThrow(() -> service.setSubscriptionAttribute(queue, "FilterPolicy", policy, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"price\":[{\"numeric\":[\"=\",\"5\"]}]}", "{\"price\":[1,{\"numeric\":[\"=\",true]}]}",
            "{\"order\":{\"price\":[{\"numeric\":[\">\",0,\"<\",1]},{\"numeric\":[\"=\",null]}]}}"})
    void anEqualComparisonIsNamedInWords(String policy) {
        String queue = service.subscribe(TOPIC, "sqs", QUEUE, REGION, Map.of()).getSubscriptionArn();

        AwsException refused = assertThrows(AwsException.class,
                () -> service.setSubscriptionAttribute(queue, "FilterPolicy", policy, REGION));

        assertTrue(refused.getMessage().startsWith("Invalid parameter: FilterPolicy: Value of equals must be numeric\n"),
                refused.getMessage());
    }

    /** One stored before these values were refused stays as it is, and what it had is put back. */
    @Test
    void whatASubscriptionHadIsNotAskedAgain() {
        String arn = service.subscribe(TOPIC, "sqs", QUEUE, REGION, Map.of()).getSubscriptionArn();
        Subscription stored = subscriptions.scan(key -> true).getFirst();
        stored.setAttributes(new HashMap<>(Map.of("RawMessageDelivery", "sideways", "FilterPolicy", "not-json")));

        assertEquals(arn, service.subscribe(TOPIC, "sqs", QUEUE, REGION, Map.of("RawMessageDelivery", "sideways"))
                .getSubscriptionArn());
        service.setSubscriptionAttribute(arn, "RawMessageDelivery", "sideways", REGION);
        service.setSubscriptionAttribute(arn, "FilterPolicy", "{}", REGION);
        service.restoreSubscriptionAttribute(arn, "FilterPolicy", "not-json", REGION);
        service.setSubscriptionAttribute(arn, "FilterPolicy", "not-json", REGION);

        assertEquals("not-json", service.getSubscriptionAttributes(arn, REGION).get("FilterPolicy"));
        assertTrue(service.restoreSubscription(TOPIC, "carrierpigeon", "nest-42", REGION, Map.of()).created());
    }

    @Test
    void anEndpointThatHasNotConfirmedIsNotUnsubscribed() {
        String mail = service.subscribe(TOPIC, "email", "orders@example.com", REGION, Map.of()).getSubscriptionArn();
        String phone = service.subscribe(TOPIC, "sms", "+15555550100", REGION, Map.of()).getSubscriptionArn();

        AwsException refused = assertThrows(AwsException.class, () -> service.unsubscribe(mail, REGION));

        assertEquals("InvalidParameter", refused.getErrorCode());
        assertEquals("Invalid parameter: SubscriptionArn Reason: Cannot unsubscribe a subscription that is pending"
                + " confirmation", refused.getMessage());
        assertEquals("false", service.getSubscriptionAttributes(phone, REGION).get("PendingConfirmation"));
        service.unsubscribe(phone, REGION);
        assertEquals(List.of(mail), service.listSubscriptions(REGION).stream()
                .map(Subscription::getSubscriptionArn).toList());
        service.discardSubscription(mail, REGION);
        assertEquals(List.of(), service.listSubscriptions(REGION));
    }

    /** A phone number needs no confirmation: one that an earlier version stored as waiting for it is confirmed. */
    @Test
    void aPhoneNumberStoredAsPendingIsConfirmed() {
        String phone = service.subscribe(TOPIC, "sms", "+15555550100", REGION, Map.of()).getSubscriptionArn();
        Subscription stored = subscriptions.scan(key -> true).getFirst();
        stored.setAttributes(new HashMap<>(Map.of("PendingConfirmation", "true")));

        assertEquals("1", service.getTopicAttributes(TOPIC, REGION).get("SubscriptionsConfirmed"));
        assertEquals("false", service.getSubscriptionAttributes(phone, REGION).get("PendingConfirmation"));
        assertEquals(phone, SnsQueryHandler.listedArn(stored));
        service.unsubscribe(phone, REGION);
        assertEquals(List.of(), service.listSubscriptions(REGION));
    }

    @Test
    void unsubscribingOneThatIsGoneSucceeds() {
        assertDoesNotThrow(() -> service.unsubscribe(TOPIC + ":00000000-0000-4000-8000-000000000000", REGION));
    }

    @Test
    void theRequestThatMadeASubscriptionAuthenticatedOneThatNeedsNoConfirmation() {
        String queue = service.subscribe(TOPIC, "sqs", QUEUE, REGION, Map.of()).getSubscriptionArn();
        String mail = service.subscribe(TOPIC, "email", "orders@example.com", REGION, Map.of()).getSubscriptionArn();

        assertEquals("true", service.getSubscriptionAttributes(queue, REGION).get("ConfirmationWasAuthenticated"));
        assertEquals("false", service.getSubscriptionAttributes(mail, REGION).get("ConfirmationWasAuthenticated"));
        assertEquals("PendingConfirmation", SnsQueryHandler.listedArn(subscriptions.scan(key -> true).stream()
                .filter(held -> held.getSubscriptionArn().equals(mail)).findFirst().orElseThrow()));
    }

    private void assertRefused(String reason, String protocol, String endpoint, Map<String, String> attributes) {
        assertRefused("InvalidParameter", "Invalid parameter: " + reason, protocol, endpoint, attributes);
    }

    private void assertRefused(String code, String message, String protocol, String endpoint,
                               Map<String, String> attributes) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.subscribe(TOPIC, protocol, endpoint, REGION, attributes));
        assertEquals(message, refused.getMessage());
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private void assertRefusedLater(String reason, String subscription, String attribute, String value) {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.setSubscriptionAttribute(subscription, attribute, value, REGION));
        assertEquals("Invalid parameter: " + reason, refused.getMessage());
        assertEquals("InvalidParameter", refused.getErrorCode());
    }
}
