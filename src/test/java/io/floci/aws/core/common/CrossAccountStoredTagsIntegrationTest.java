package io.floci.aws.core.common;

import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A request of one account on a resource of another (a resource policy lets it in) is decided on the tags the
 * resource's own account holds. OpenSearch, ACM Private CA and Backup keep their resources by account and answer
 * IAM's question about one for the account the request is made in, so each is read here as another account, in another
 * Region, through the resolver the authorizers read the keys with, from a resource the real service created.
 */
@QuarkusTest
class CrossAccountStoredTagsIntegrationTest {

    private static final String OWNER_REGION = "eu-west-1";
    private static final String CALLER_REGION = "us-east-1";
    private static final String TAG = "aws:ResourceTag/team";

    @Inject
    IamConditionContextResolver conditions;

    @Inject
    OpenSearchService openSearch;

    @Inject
    AcmPcaService privateCa;

    @Inject
    BackupService backup;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String owner = account(780000000000L);
    private final String caller = account(770000000000L);

    @Test
    void anOpenSearchDomainOfAnotherAccountIsReadWithItsOwnTags() {
        String name = "guard-" + suffix();
        String arn = RequestScopes.callAs(owner, OWNER_REGION, () -> openSearch.createDomain(name,
                "OpenSearch_2.19", null, null, Map.of("team", "owner"), OWNER_REGION).getArn());
        cleanup.register(() -> RequestScopes.callAs(owner, OWNER_REGION,
                () -> openSearch.deleteDomain(name, OWNER_REGION)));

        assertEquals(List.of("owner"), teamSeenBy(caller, "es:DescribeDomain", arn));
        assertEquals(List.of("owner"), teamSeenBy(owner, "es:DescribeDomain", arn));
    }

    @Test
    void aPrivateCertificateAuthorityOfAnotherAccountIsReadWithItsOwnTags() {
        String arn = RequestScopes.callAs(owner, OWNER_REGION, () -> privateCa.create(authority(), OWNER_REGION)
                .path("CertificateAuthorityArn").stringValue());
        cleanup.register(() -> RequestScopes.callAs(owner, OWNER_REGION, () -> privateCa.delete(
                JacksonConfig.jsonMapper().createObjectNode().put("CertificateAuthorityArn", arn), OWNER_REGION)));

        assertEquals(List.of("owner"),
                teamSeenBy(caller, "acm-pca:DescribeCertificateAuthority", arn));
        assertEquals(List.of("owner"),
                teamSeenBy(owner, "acm-pca:DescribeCertificateAuthority", arn));
    }

    @Test
    void aBackupVaultOfAnotherAccountIsReadWithItsOwnTagsNotThoseOfTheCallersVaultOfTheSameName() {
        String name = "guard-vault-" + suffix();
        String arn = RequestScopes.callAs(owner, OWNER_REGION, () -> backup.createBackupVault(name, null, null,
                Map.of("team", "owner"), OWNER_REGION).getBackupVaultArn());
        cleanup.register(() -> RequestScopes.callAs(owner, OWNER_REGION, () -> {
            backup.deleteBackupVault(name, OWNER_REGION);
            return null;
        }));
        RequestScopes.callAs(caller, OWNER_REGION, () -> backup.createBackupVault(name, null, null,
                Map.of("team", "caller"), OWNER_REGION));
        cleanup.register(() -> RequestScopes.callAs(caller, OWNER_REGION, () -> {
            backup.deleteBackupVault(name, OWNER_REGION);
            return null;
        }));

        assertEquals(List.of("owner"), teamSeenBy(caller, "backup:DescribeBackupVault", arn));
        assertEquals(List.of("owner"), teamSeenBy(owner, "backup:DescribeBackupVault", arn));
    }

    @Test
    void aResourceTheOwnerNeverCreatedHasNoTagsForTheCaller() {
        String arn = "arn:aws:backup:" + OWNER_REGION + ":" + owner + ":backup-vault:never-created";

        assertNull(seenBy(caller, "backup:DescribeBackupVault", arn));
    }

    private List<String> teamSeenBy(String account, String action, String arn) {
        Map<String, List<String>> tags = seenBy(account, action, arn);
        return tags == null ? null : tags.get(TAG);
    }

    private Map<String, List<String>> seenBy(String account, String action, String arn) {
        return RequestScopes.callAs(account, CALLER_REGION, () -> conditions.resourceTags(action, arn));
    }

    private static ObjectNode authority() {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        request.put("CertificateAuthorityType", "ROOT");
        ObjectNode configuration = request.putObject("CertificateAuthorityConfiguration");
        configuration.put("KeyAlgorithm", "RSA_2048");
        configuration.put("SigningAlgorithm", "SHA256WITHRSA");
        configuration.putObject("Subject").put("CommonName", "guard.example.com");
        request.putArray("Tags").addObject().put("Key", "team").put("Value", "owner");
        return request;
    }

    private static String account(long floor) {
        return Long.toString(ThreadLocalRandom.current().nextLong(floor, floor + 9999999999L));
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
