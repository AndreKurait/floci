package io.floci.aws.testing;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.quarkus.arc.Arc;
import org.eclipse.microprofile.config.ConfigProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;

import java.util.concurrent.ThreadLocalRandom;

/** Random account IDs for tests with isolated account state. */
public final class TestAccounts {

    private TestAccounts() {
    }

    public static String randomId() {
        return Long.toString(ThreadLocalRandom.current().nextLong(100_000_000_000L, 1_000_000_000_000L));
    }

    /**
     * What a test may do everything in {@code account} with: its ID as the access key, or where Floci checks
     * signatures, which such a key can't give, the access key of a new user.
     */
    static AwsCredentials administrator(String account) {
        if (!ConfigProvider.getConfig().getOptionalValue("floci.auth.validate-signatures", Boolean.class)
                .orElse(false)) {
            return AwsBasicCredentials.create(account, "test");
        }
        IamService iam = Arc.container().instance(IamService.class).get();
        AccessKey key = RequestScopes.callAs(account, () -> {
            iam.createUser("administrator", "/");
            iam.putUserPolicy("administrator", "everything", IamTestPolicies.allow("\"*\"", "*"));
            return iam.createAccessKey("administrator");
        });
        return AwsBasicCredentials.create(key.getAccessKeyId(), key.getSecretAccessKey());
    }
}
