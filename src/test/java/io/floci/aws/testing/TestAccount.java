package io.floci.aws.testing;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;

import java.util.ArrayList;
import java.util.List;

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

    @Override
    public void afterEach(ExtensionContext context) {
        clients.forEach(SdkClient::close);
    }
}
