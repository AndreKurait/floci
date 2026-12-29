package io.floci.aws.testing;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * An account that one test alone uses, with SDK clients that call it as its root. Whatever such a test finds there is
 * its own, so it needs no unique names, no inventory from before it and, unless it starts containers, no clean-up. The
 * clients are closed after the test.
 *
 * <pre>{@code
 * @RegisterExtension
 * final TestAccount account = new TestAccount();
 * private final KinesisClient kinesis = account.client(KinesisClient.builder());
 * }</pre>
 */
public final class TestAccount implements AfterEachCallback {

    private final String id = TestAccounts.randomId();
    private final List<SdkClient> clients = new ArrayList<>();

    public String id() {
        return id;
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(B builder) {
        return client(builder, Region.US_EAST_1);
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            B builder, Region region) {
        C client = AwsTestClients.create(builder, id, region);
        clients.add(client);
        return client;
    }

    /** The access key of a new user of the account. {@code policy} is the only policy the user has. */
    public AccessKey user(String policy) {
        String name = "user-" + UUID.randomUUID();
        IamClient iam = client(IamClient.builder());
        iam.createUser(request -> request.userName(name));
        iam.putUserPolicy(request -> request.userName(name).policyName("test").policyDocument(policy));
        return iam.createAccessKey(request -> request.userName(name)).accessKey();
    }

    /** A client in us-east-1 that calls as a new {@link #user} with {@code policy}. */
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C userClient(
            B builder, String policy) {
        return userClient(builder, Region.US_EAST_1, policy);
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C userClient(
            B builder, Region region, String policy) {
        AccessKey key = user(policy);
        C client = AwsTestClients.create(builder, key.accessKeyId(), key.secretAccessKey(), region);
        clients.add(client);
        return client;
    }

    @Override
    public void afterEach(ExtensionContext context) {
        clients.forEach(SdkClient::close);
    }
}
