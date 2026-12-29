package io.floci.aws.services.sns;

import io.floci.aws.services.sns.model.Subscription;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** What a confirmation token does, as the checks of AWS's evaluation suite measured it. */
class SnsConfirmationTokensTest {

    private static final String REGION = SnsBatchFixture.REGION;

    private final SnsService sns = new SnsBatchFixture().snsService;

    @Test
    void aTokenAnswersWithItsSubscriptionUntilThatOneIsRemoved() {
        Subscription pending = pending("orders", "https://example.com/orders");
        String topic = pending.getTopicArn();
        String token = token(pending);

        assertEquals(pending.getSubscriptionArn(), sns.confirmSubscription(topic, token, REGION));
        assertEquals(pending.getSubscriptionArn(), sns.confirmSubscription(topic, token, true, REGION));
        assertEquals(List.of("false", "false"), List.of(
                attribute(pending, "PendingConfirmation"), attribute(pending, "ConfirmationWasAuthenticated")));
        assertEquals(1, sns.listSubscriptionsByTopic(topic, REGION).size());

        sns.unsubscribe(pending.getSubscriptionArn(), REGION);

        assertRefused("NotFound", 404, "Subscription does not exist",
                () -> sns.confirmSubscription(topic, token, REGION));
        assertEquals(List.of(), sns.listSubscriptionsByTopic(topic, REGION));
    }

    // Catches: the subscription of the topic the request names confirmed with the token of another.
    @Test
    void aTokenConfirmsItsOwnSubscriptionWhateverTopicIsNamed() {
        Subscription orders = pending("orders", "https://example.com/hook");
        Subscription invoices = pending("invoices", "https://example.com/hook");
        assertNotEquals(token(orders), token(invoices));

        assertEquals(orders.getSubscriptionArn(),
                sns.confirmSubscription(invoices.getTopicArn(), token(orders), REGION));

        assertEquals("false", attribute(orders, "PendingConfirmation"));
        assertEquals("true", attribute(invoices, "PendingConfirmation"));
        assertEquals(invoices.getSubscriptionArn(),
                sns.confirmSubscription(invoices.getTopicArn(), token(invoices), REGION));
        assertEquals("false", attribute(invoices, "PendingConfirmation"));
    }

    @ParameterizedTest
    @CsvSource({
        "not-a-real-token, Invalid token",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, Invalid parameter: Token",
        // As long as one that was issued, without its mark.
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa,"
                + " Invalid parameter: Token"
    })
    void aTokenThatWasNeverIssuedConfirmsNothing(String token, String message) {
        Subscription pending = pending("orders", "https://example.com/orders");

        assertRefused("InvalidParameter", 400, message,
                () -> sns.confirmSubscription(pending.getTopicArn(), token, REGION));

        assertEquals("true", attribute(pending, "PendingConfirmation"));
    }

    private Subscription pending(String topic, String endpoint) {
        String arn = sns.createTopic(topic, Map.of(), Map.of(), REGION).getTopicArn();
        return sns.subscribe(arn, "https", endpoint, REGION, Map.of());
    }

    private String attribute(Subscription subscription, String name) {
        return sns.getSubscriptionAttributes(subscription.getSubscriptionArn(), REGION).get(name);
    }

    private static String token(Subscription subscription) {
        return subscription.getAttributes().get("ConfirmationToken");
    }
}
