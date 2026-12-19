package io.floci.aws.services.kms;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantOperation;
import software.amazon.awssdk.services.kms.model.KmsException;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(KmsManagedKeyGrantFlagSdkIntegrationTest.Profile.class)
class KmsManagedKeyGrantFlagSdkIntegrationTest {
    private static final String ACCOUNT = "000000001540";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(new IamEnforcementProfile().getConfigOverrides());
            settings.put("floci.services.kms.block-aws-managed-key-grants", "false");
            return settings;
        }
    }

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "eu-west-1"})
    void ordinarySignedKmsCallerRequiresIamPermissionAndExplicitDenialsStillWin(String region) {
        String name = "kms-client-" + UUID.randomUUID();
        String rootAuthorization = EnforcementFixtures.auth(ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, endpoint.getPort(), rootAuthorization, name);
        try (KmsClient root = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.of(region));
             KmsClient client = AwsTestClients.create(KmsClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.of(region))) {
            String key = root.describeKey(request -> request.keyId("alias/aws/s3")).keyMetadata().arn();
            String grantee = "arn:aws:iam::" + ACCOUNT + ":user/" + name;
            KmsException noPermission = assertThrows(KmsException.class, () -> client.createGrant(request -> request
                    .keyId(key).granteePrincipal(grantee).operations(GrantOperation.DECRYPT)));
            assertEquals("AccessDeniedException", noPermission.awsErrorDetails().errorCode());
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), rootAuthorization, name, "grants", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                      "Action":["kms:CreateGrant","kms:ListGrants"],"Resource":"%s"}]}""".formatted(key));
            KmsException dryRun = assertThrows(KmsException.class, () -> client.createGrant(request -> request
                    .keyId(key).granteePrincipal(grantee).operations(GrantOperation.DECRYPT).dryRun(true)));
            assertEquals("DryRunOperationException", dryRun.awsErrorDetails().errorCode());
            assertTrue(root.listGrants(request -> request.keyId(key)).grants().isEmpty());
            String grant = client.createGrant(request -> request.keyId(key).granteePrincipal(grantee)
                    .operations(GrantOperation.DECRYPT)
                    .constraints(value -> value.encryptionContextSubset(Map.of("Project", "customer")))).grantId();
            assertTrue(client.listGrants(request -> request.keyId(key)).grants().stream()
                    .anyMatch(value -> value.grantId().equals(grant)
                            && value.constraints().encryptionContextSubset().equals(Map.of("Project", "customer"))));
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), rootAuthorization, name, "deny-grants", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Deny",
                      "Action":"kms:CreateGrant","Resource":"*"}]}""");
            KmsException denied = assertThrows(KmsException.class, () -> client.createGrant(request -> request
                    .keyId(key).granteePrincipal(grantee).operations(GrantOperation.DECRYPT)));
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            assertEquals(1, root.listGrants(request -> request.keyId(key)).grants().size());
            root.retireGrant(request -> request.keyId(key).grantId(grant));
            assertFalse(root.listGrants(request -> request.keyId(key)).grants().stream()
                    .anyMatch(value -> value.grantId().equals(grant)));
        }
    }
}
