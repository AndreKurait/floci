package io.floci.aws.services.iam;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.sts.StsClient;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Declared administrators while signatures are not checked yet: their keys work, and IAM decides what they may do. */
@QuarkusTest
@TestProfile(IamBootstrapBeforeSignatureChecksIntegrationTest.Profile.class)
class IamBootstrapBeforeSignatureChecksIntegrationTest {
    private static final String KEY = "AKIAABCDEFGHIJKLMNOP";
    private static final String SECRET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMN0123456789";
    @TestHTTPResource("/")
    URI endpoint;

    public static class Profile extends IamBootstrapPrincipalsIntegrationTest.Profile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.auth.validate-signatures", "false");
            overrides.put("floci.services.s3.enforce-auth", "false");
            return overrides;
        }
    }

    private StaticCredentialsProvider credentials(String key, String secret) {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(key, secret));
    }

    private String callerArn(String key, String secret) {
        try (StsClient sts = StsClient.builder().endpointOverride(endpoint).region(Region.EU_WEST_1)
                .credentialsProvider(credentials(key, secret)).build()) {
            return sts.getCallerIdentity().arn();
        }
    }

    @Test
    void aDeclaredKeyActsAsItsAdministratorWhateverTheSecret() {
        assertEquals("arn:aws:iam::222222222222:user/bootstrap-admin", callerArn(KEY, SECRET));
        assertEquals("arn:aws:iam::222222222222:user/bootstrap-admin", callerArn(KEY, "not-the-declared-secret"));
    }

    @Test
    void anExplicitDenyHoldsForTheAdministrator() {
        try (IamClient iam = IamClient.builder().endpointOverride(endpoint).region(Region.EU_WEST_1)
                .credentialsProvider(credentials(KEY, SECRET)).build()) {
            iam.putUserPolicy(request -> request.userName("bootstrap-admin").policyName("deny-create")
                    .policyDocument("""
                            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"iam:CreateUser","Resource":"*"}]}
                            """));
            try {
                assertEquals(403, assertThrows(IamException.class,
                        () -> iam.createUser(request -> request.userName("must-not-exist"))).statusCode());
            } finally {
                iam.deleteUserPolicy(request -> request.userName("bootstrap-admin").policyName("deny-create"));
            }
        }
    }
}
