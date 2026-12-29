package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@code SubscriptionPrincipal} of GetSubscriptionAttributes, which AWS's evaluation suite records with the ARN of
 * the identity that sent the Subscribe.
 */
@QuarkusTest
class SnsSubscriptionPrincipalIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final SnsClient root = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1);
    private final IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1);

    @Test
    void aSubscriptionReportsTheIdentityThatMadeIt() {
        String topic = root.createTopic(request -> request.name("principal-" + UUID.randomUUID())).topicArn();
        cleanup.register(() -> root.deleteTopic(request -> request.topicArn(topic)));
        String userName = "principal-" + UUID.randomUUID();
        String user = iam.createUser(request -> request.userName(userName)).user().arn();
        cleanup.register(() -> iam.deleteUser(request -> request.userName(userName)));
        AccessKey key = iam.createAccessKey(request -> request.userName(userName)).accessKey();
        cleanup.register(() -> iam.deleteAccessKey(request -> request.userName(userName)
                .accessKeyId(key.accessKeyId())));

        assertEquals("arn:aws:iam::000000000000:root", principal(subscribe(root, topic, "a@example.com")));
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.US_EAST_1)) {
            String made = subscribe(sns, topic, "b@example.com");
            assertEquals(user, principal(made));
            // The same subscription asked for again stays the one of the identity that made it.
            assertEquals(made, subscribe(root, topic, "b@example.com"));
            assertEquals(user, principal(made));
        }
    }

    @Test
    void noRequestWritesIt() {
        String topic = root.createTopic(request -> request.name("principal-" + UUID.randomUUID())).topicArn();
        cleanup.register(() -> root.deleteTopic(request -> request.topicArn(topic)));
        String subscription = subscribe(root, topic, "a@example.com");

        assertAwsError("InvalidParameter", 400, () -> root.setSubscriptionAttributes(request -> request
                .subscriptionArn(subscription).attributeName("SubscriptionPrincipal").attributeValue("me")));
        assertAwsError("InvalidParameter", 400, () -> root.subscribe(request -> request.topicArn(topic)
                .protocol("email").endpoint("b@example.com").attributes(Map.of("SubscriptionPrincipal", "me"))));

        assertEquals("arn:aws:iam::000000000000:root", principal(subscription));
    }

    private static String subscribe(SnsClient sns, String topic, String address) {
        return sns.subscribe(request -> request.topicArn(topic).protocol("email").endpoint(address)
                .returnSubscriptionArn(true)).subscriptionArn();
    }

    private String principal(String subscription) {
        return root.getSubscriptionAttributes(request -> request.subscriptionArn(subscription)).attributes()
                .get("SubscriptionPrincipal");
    }
}
