package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A subscription confirmed with {@code AuthenticateOnUnsubscribe} is removed by a signed request alone ("Disallows
 * unauthenticated unsubscribes of the subscription", the API reference's page of ConfirmSubscription).
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsUnsignedUnsubscribeTest {

    private static final String REGION = SnsBatchFixture.REGION;
    private static final String REFUSAL = "This subscription may only be deleted by an authorized user.";
    private static final String SIGNED_FOR_SNS =
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20260101/us-east-1/sns/aws4_request, SignedHeaders=host";

    private final SnsBatchFixture fixture = new SnsBatchFixture();
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SnsQueryHandler query = new SnsQueryHandler(fixture.snsService, mock(SnsKeyAuthorizer.class),
            mock(SnsCallerArns.class));
    private final SnsJsonHandler json = new SnsJsonHandler(fixture.snsService, mock(SnsKeyAuthorizer.class),
            mock(SnsCallerArns.class), mapper);

    // Catches: the flag dropped at the confirmation, and a header that is no signature for SNS taken as one.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "Bearer token",
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20260101/us-east-1/s3/aws4_request, SignedHeaders=host"})
    void onlyASignedRequestRemovesASubscriptionConfirmedWithTheFlag(String authorization) {
        Subscription byQuery = pending();
        MultivaluedMap<String, String> confirmation = confirmation(byQuery);
        confirmation.add("AuthenticateOnUnsubscribe", "true");
        assertEquals(200, query.handle("ConfirmSubscription", confirmation, REGION, SIGNED_FOR_SNS).getStatus());
        Subscription byJson = pending();
        json.handle("ConfirmSubscription", mapper.valueToTree(Map.of("TopicArn", byJson.getTopicArn(), "Token",
                token(byJson), "AuthenticateOnUnsubscribe", "true")), REGION, SIGNED_FOR_SNS);

        // The link of the confirmation message, opened once more without a signature.
        assertEquals(200, query.handle("ConfirmSubscription", confirmation(byQuery), REGION, authorization)
                .getStatus());

        for (String arn : List.of(byQuery.getSubscriptionArn(), byJson.getSubscriptionArn())) {
            assertEquals("true", fixture.snsService.getSubscriptionAttributes(arn, REGION)
                    .get("ConfirmationWasAuthenticated"));
            Response refused = query.handle("Unsubscribe", named(arn), REGION, authorization);
            assertEquals(403, refused.getStatus());
            assertTrue(refused.getEntity().toString().contains("<Code>AuthorizationError</Code>"));
            assertTrue(refused.getEntity().toString().contains("<Message>" + REFUSAL + "</Message>"));
            assertRefused("AuthorizationError", 403, REFUSAL, () -> json.handle("Unsubscribe",
                    mapper.valueToTree(Map.of("SubscriptionArn", arn)), REGION, authorization));
            assertTrue(listed(arn));
        }

        assertEquals(200, query.handle("Unsubscribe", named(byQuery.getSubscriptionArn()), REGION, SIGNED_FOR_SNS)
                .getStatus());
        json.handleAsRole("Unsubscribe", mapper.valueToTree(Map.of("SubscriptionArn", byJson.getSubscriptionArn())),
                REGION, "arn:aws:iam::000000000000:role/integration");
        assertEquals(List.of(), fixture.snsService.listSubscriptions(REGION));
    }

    // AWS's evaluation suite records both: a signed confirmation without the flag leaves the link open to anyone.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "false")
    void anyoneRemovesASubscriptionConfirmedWithoutTheFlag(String flag) {
        Subscription open = pending();
        MultivaluedMap<String, String> confirmation = confirmation(open);
        if (flag != null) {
            confirmation.add("AuthenticateOnUnsubscribe", flag);
        }
        query.handle("ConfirmSubscription", confirmation, REGION, SIGNED_FOR_SNS);
        assertEquals("false", fixture.snsService.getSubscriptionAttributes(open.getSubscriptionArn(), REGION)
                .get("ConfirmationWasAuthenticated"));

        assertEquals(200, query.handle("Unsubscribe", named(open.getSubscriptionArn()), REGION, null).getStatus());

        assertEquals(List.of(), fixture.snsService.listSubscriptions(REGION));
    }

    private Subscription pending() {
        int made = fixture.snsService.listSubscriptions(REGION).size();
        String topic = fixture.snsService.createTopic("unsubscribe-" + made, Map.of(), Map.of(), REGION).getTopicArn();
        return fixture.snsService.subscribe(topic, "http", "http://localhost:9999/hook", REGION, Map.of());
    }

    private static MultivaluedMap<String, String> confirmation(Subscription pending) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("TopicArn", pending.getTopicArn());
        params.add("Token", token(pending));
        return params;
    }

    private static String token(Subscription pending) {
        return pending.getAttributes().get("ConfirmationToken");
    }

    private static MultivaluedMap<String, String> named(String subscriptionArn) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("SubscriptionArn", subscriptionArn);
        return params;
    }

    private boolean listed(String subscriptionArn) {
        return fixture.snsService.listSubscriptions(REGION).stream()
                .anyMatch(subscription -> subscriptionArn.equals(subscription.getSubscriptionArn()));
    }
}
