package io.floci.aws.services.opensearch;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantListEntry;
import software.amazon.awssdk.services.kms.model.GrantOperation;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.opensearch.model.DomainStatus;
import software.amazon.awssdk.services.opensearch.model.EncryptionAtRestOptions;
import software.amazon.awssdk.services.opensearch.model.OpenSearchException;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class OpenSearchKmsGrantIntegrationTest {

    private static final String ACCOUNT = "000000001539";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "eu-west-1"})
    void defaultManagedEncryptionCreatesServiceGrantButDirectCreateGrantRemainsDenied(String region) {
        String name = "kms-domain-" + UUID.randomUUID().toString().substring(0, 8);
        try (OpenSearchClient es = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.of(region));
             KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.of(region))) {
            DomainStatus domain = es.createDomain(request -> request.domainName(name).engineVersion("OpenSearch_2.19")
                    .encryptionAtRestOptions(options -> options.enabled(true))).domainStatus();
            cleanup.register(() -> {
                try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT,
                        Region.of(region), endpoint)) {
                    try {
                        client.deleteDomain(request -> request.domainName(name));
                    } catch (OpenSearchException error) {
                        if (!"ResourceNotFoundException".equals(error.awsErrorDetails().errorCode())) {
                            throw error;
                        }
                    }
                }
            });
            String keyArn = domain.encryptionAtRestOptions().kmsKeyId();
            assertTrue(domain.encryptionAtRestOptions().enabled());
            assertEquals(kms.describeKey(request -> request.keyId("alias/aws/es")).keyMetadata().arn(), keyArn);
            List<GrantListEntry> grants = kms.listGrants(request -> request.keyId(keyArn)).grants();
            GrantListEntry grant = grants.stream()
                    .filter(entry -> domain.arn().equals(entry.constraints().encryptionContextSubset().get("domainARN")))
                    .findFirst().orElseThrow();
            assertEquals("es." + region + ".amazonaws.com", grant.granteePrincipal());
            assertEquals(grant.granteePrincipal(), grant.retiringPrincipal());
            assertTrue(grant.operations().contains(GrantOperation.CREATE_GRANT));
            assertEquals(Map.of("domainARN", domain.arn()), grant.constraints().encryptionContextSubset());
            KmsException denied = assertThrows(KmsException.class, () -> kms.createGrant(request -> request
                    .keyId(keyArn).granteePrincipal("arn:aws:iam::" + ACCOUNT + ":role/direct")
                    .operations(GrantOperation.DECRYPT)));
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            es.deleteDomain(request -> request.domainName(name));
            assertFalse(kms.listGrants(request -> request.keyId(keyArn)).grants().stream()
                    .anyMatch(entry -> entry.grantId().equals(grant.grantId())));
        }
    }

    @Test
    void anotherServicesManagedKeyCannotBeUsedAndRejectedCreateLeavesNoDomainOrGrant() {
        String name = "kms-wrong-" + UUID.randomUUID().toString().substring(0, 8);
        try (OpenSearchClient es = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.US_EAST_1);
             KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String key = kms.describeKey(request -> request.keyId("alias/aws/ebs")).keyMetadata().arn();
            int before = kms.listGrants(request -> request.keyId(key)).grants().size();
            assertThrows(OpenSearchException.class, () -> es.createDomain(request -> request.domainName(name)
                    .encryptionAtRestOptions(options -> options.enabled(true).kmsKeyId(key))));
            assertThrows(OpenSearchException.class, () -> es.describeDomain(request -> request.domainName(name)));
            assertEquals(before, kms.listGrants(request -> request.keyId(key)).grants().size());
        }
    }

    @Test
    void explicitCallerDenyOverridesManagedServicePolicyAndLeavesNoGrant() {
        String name = "kms-denied-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "kms-user-" + UUID.randomUUID().toString().substring(0, 8);
        String rootAuthorization = EnforcementFixtures.auth(ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, endpoint.getPort(), rootAuthorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), rootAuthorization, user, "service-but-no-grants", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"es:*","Resource":"*"},
                  {"Effect":"Deny","Action":"kms:CreateGrant","Resource":"*"}
                ]}""");
        try (OpenSearchClient caller = AwsTestClients.create(OpenSearchClient.builder(),
                     credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1);
             OpenSearchClient root = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.US_EAST_1);
             KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String key = kms.describeKey(request -> request.keyId("alias/aws/es")).keyMetadata().arn();
            int before = kms.listGrants(request -> request.keyId(key)).grants().size();
            assertThrows(OpenSearchException.class, () -> caller.createDomain(request -> request.domainName(name)
                    .encryptionAtRestOptions(options -> options.enabled(true))));
            assertThrows(OpenSearchException.class, () -> root.describeDomain(request -> request.domainName(name)));
            assertEquals(before, kms.listGrants(request -> request.keyId(key)).grants().size());
        }
    }

    @Test
    void enablingEncryptionOnAnExistingDomainCreatesItsGrantAndCannotBeDisabled() {
        String name = "kms-update-" + UUID.randomUUID().toString().substring(0, 8);
        try (OpenSearchClient es = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, Region.US_EAST_1);
             KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            es.createDomain(request -> request.domainName(name).engineVersion("OpenSearch_2.19"));
            cleanup.register(() -> {
                try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT,
                        Region.US_EAST_1, endpoint)) {
                    try {
                        client.deleteDomain(request -> request.domainName(name));
                    } catch (OpenSearchException error) {
                        if (!"ResourceNotFoundException".equals(error.awsErrorDetails().errorCode())) {
                            throw error;
                        }
                    }
                }
            });
            es.updateDomainConfig(request -> request.domainName(name)
                    .encryptionAtRestOptions(options -> options.enabled(true)));
            EncryptionAtRestOptions options = es.describeDomain(request -> request.domainName(name))
                    .domainStatus().encryptionAtRestOptions();
            assertTrue(options.enabled());
            assertTrue(kms.listGrants(request -> request.keyId(options.kmsKeyId())).grants().stream()
                    .anyMatch(grant -> ("arn:aws:es:us-east-1:" + ACCOUNT + ":domain/" + name)
                            .equals(grant.constraints().encryptionContextSubset().get("domainARN"))));
            OpenSearchException disable = assertThrows(OpenSearchException.class, () -> es.updateDomainConfig(
                    request -> request.domainName(name).encryptionAtRestOptions(encryption -> encryption.enabled(false))));
            assertEquals("ValidationException", disable.awsErrorDetails().errorCode());
            assertEquals("Once enabled, encryption at rest cannot be disabled", disable.awsErrorDetails().errorMessage());
            String anotherKey = kms.createKey(request -> request.description("OpenSearch immutable key validation"))
                    .keyMetadata().arn();
            cleanup.register(() -> {
                try (KmsClient client = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint)) {
                    client.scheduleKeyDeletion(request -> request.keyId(anotherKey).pendingWindowInDays(7));
                }
            });
            OpenSearchException change = assertThrows(OpenSearchException.class, () -> es.updateDomainConfig(
                    request -> request.domainName(name)
                            .encryptionAtRestOptions(encryption -> encryption.enabled(true).kmsKeyId(anotherKey))));
            assertEquals("ValidationException", change.awsErrorDetails().errorCode());
            assertEquals("Changing KMS Key ID is not supported", change.awsErrorDetails().errorMessage());
            assertTrue(kms.listGrants(request -> request.keyId(anotherKey)).grants().isEmpty());
            assertTrue(es.describeDomain(request -> request.domainName(name))
                    .domainStatus().encryptionAtRestOptions().enabled());
            assertEquals(options.kmsKeyId(), es.describeDomain(request -> request.domainName(name))
                    .domainStatus().encryptionAtRestOptions().kmsKeyId());
        }
    }
    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "eu-west-1", "us-gov-west-1", "cn-north-1"})
    void serviceAuthorizedUserCanUseManagedKeyWithoutAnAccountOverride(String region) {
        String name = "kms-user-domain-" + UUID.randomUUID().toString().substring(0, 8);
        String user = "kms-allowed-" + UUID.randomUUID().toString().substring(0, 8);
        String rootAuthorization = EnforcementFixtures.auth(ACCOUNT, region, "iam");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, endpoint.getPort(), rootAuthorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), rootAuthorization, user, "use-opensearch", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"es:*","Resource":"*"}
                ]}""");
        try (OpenSearchClient caller = AwsTestClients.create(OpenSearchClient.builder(), credentials.accessKeyId(),
                     credentials.secretAccessKey(), Region.of(region))) {
            DomainStatus domain = caller.createDomain(request -> request.domainName(name).engineVersion("OpenSearch_2.19")
                    .encryptionAtRestOptions(options -> options.enabled(true).kmsKeyId("alias/aws/es"))).domainStatus();
            cleanup.register(() -> {
                try (OpenSearchClient client = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT,
                        Region.of(region), endpoint)) {
                    client.deleteDomain(request -> request.domainName(name));
                }
            });
            assertTrue(domain.encryptionAtRestOptions().enabled());
            assertTrue(domain.encryptionAtRestOptions().kmsKeyId().contains(":kms:" + region + ":" + ACCOUNT + ":key/"));
        }
    }

}
