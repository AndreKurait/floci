package io.floci.aws.services.ecr.registry;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Under IAM enforcement the legacy {@code test} key and an account's 12-digit key act as the account root for every
 * other API, so they log in to the registry as the root too: {@code GetAuthorizationToken} gives them a password, and
 * the registry takes it as the root's.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EcrRootKeyLoginIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    EcrRegistryAuthorization registryAuthorization;

    // Catches: docker login refused under enforcement for the keys every other API takes as the account root.
    @ParameterizedTest
    @ValueSource(strings = {"191919191920", "test"})
    void aRootKeyLogsInAsTheAccountRoot(String accessKeyId) {
        String token;
        try (EcrClient ecr = AwsTestClients.create(EcrClient.builder(), accessKeyId, Region.of(REGION))) {
            token = ecr.getAuthorizationToken().authorizationData().getFirst().authorizationToken();
        }

        EcrRegistryAuthorization.Identity identity = registryAuthorization.authenticate("Basic " + token, REGION);

        String account = "test".equals(accessKeyId) ? identity.token().accountId() : accessKeyId;
        assertEquals("arn:aws:iam::" + account + ":root", identity.caller().principalArn());
    }
}
