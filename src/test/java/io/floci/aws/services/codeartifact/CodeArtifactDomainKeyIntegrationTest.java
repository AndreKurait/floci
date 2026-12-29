package io.floci.aws.services.codeartifact;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codeartifact.CodeartifactClient;
import software.amazon.awssdk.services.codeartifact.model.CodeartifactException;
import software.amazon.awssdk.services.codeartifact.model.DomainSummary;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantConstraints;
import software.amazon.awssdk.services.kms.model.GrantListEntry;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.kms.model.OriginType;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A domain's customer managed key, whoever asks: the grant CodeArtifact holds on it, and the keys it refuses. */
@QuarkusTest
class CodeArtifactDomainKeyIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;
    private static final String DOMAIN = "keyed";

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private CodeartifactClient codeArtifact;
    private KmsClient kms;

    @BeforeEach
    void open() {
        codeArtifact = AwsTestClients.create(CodeartifactClient.builder(), account, REGION);
        kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
    }

    @AfterEach
    void close() {
        codeArtifact.close();
        kms.close();
    }

    // Catches: a domain whose key holds no grant, one for more than the domain or one that outlives it, and a domain
    // that follows an alias to another key.
    @Test
    void aDomainHoldsAGrantOnTheKeyItsAliasNamedUntilItIsDeleted() {
        String first = key();
        String second = key();
        String alias = "alias/" + EnforcementFixtures.uniqueName("domain");
        kms.createAlias(request -> request.aliasName(alias).targetKeyId(first));

        assertEquals(first, create(DOMAIN, alias));
        List<GrantListEntry> grants = grants(first);
        assertEquals(1, grants.size(), String.valueOf(grants));
        GrantListEntry grant = grants.getFirst();
        String service = "codeartifact.us-east-1.amazonaws.com";
        assertEquals(List.of(service, service), List.of(grant.granteePrincipal(), grant.retiringPrincipal()));
        assertEquals(Set.of("Decrypt", "Encrypt", "GenerateDataKey", "ReEncryptTo", "RetireGrant"),
                Set.copyOf(grant.operationsAsStrings()));
        assertEquals(GrantConstraints.builder().encryptionContextSubset(Map.of("aws:codeartifact:domain",
                arn(DOMAIN))).build(), grant.constraints());

        kms.updateAlias(request -> request.aliasName(alias).targetKeyId(second));
        codeArtifact.createRepository(request -> request.domain(DOMAIN).repository("libraries"));
        assertEquals(second, create("other", alias));
        assertEquals(List.of(first, second), List.of(described(DOMAIN), described("other")));
        assertEquals(List.of(1, 1), List.of(grants(first).size(), grants(second).size()));

        assertThrows(CodeartifactException.class, () -> codeArtifact.deleteDomain(request -> request.domain(DOMAIN)));
        assertEquals(1, grants(first).size());
        codeArtifact.deleteRepository(request -> request.domain(DOMAIN).repository("libraries"));
        codeArtifact.deleteDomain(request -> request.domain(DOMAIN));
        assertEquals(List.of(0, 1), List.of(grants(first).size(), grants(second).size()));
    }

    // Catches: a domain created on a key CodeArtifact could not encrypt its assets with, or a refused one that keeps
    // its name.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "RSA | KMS key type not supported. The key must be symmetric",
            "HMAC | KMS key type not supported. The key must be symmetric",
            "missing | KMS key not found: %s",
            "missing alias | KMS key not found: %s",
            "another Region | KMS key not found: %s",
            "disabled | KMS key is invalid or lacks permission to create grants.",
            "deleted | KMS key is invalid or lacks permission to create grants.",
            "without material | KMS key is invalid or lacks permission to create grants."})
    void aKeyThatCannotEncryptTheDomainIsRefused(String kind, String message) {
        String usable = key();
        String key = switch (kind) {
            case "RSA" -> kms.createKey(request -> request.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            case "HMAC" -> kms.createKey(request -> request.keySpec(KeySpec.HMAC_256)
                    .keyUsage(KeyUsageType.GENERATE_VERIFY_MAC)).keyMetadata().arn();
            case "missing" -> "11111111-2222-3333-4444-555555555555";
            case "missing alias" -> "alias/" + EnforcementFixtures.uniqueName("later");
            case "another Region" -> usable.replace(":us-east-1:", ":eu-west-1:");
            case "without material" -> kms.createKey(request -> request.origin(OriginType.EXTERNAL)).keyMetadata()
                    .arn();
            default -> key();
        };
        if ("disabled".equals(kind)) {
            kms.disableKey(request -> request.keyId(key));
        } else if ("deleted".equals(kind)) {
            kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
        }

        CodeartifactException refused = assertThrows(CodeartifactException.class, () -> create(DOMAIN, key));
        assertEquals(List.of("ValidationException", 400, message.formatted(key)),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode(),
                        refused.awsErrorDetails().errorMessage()));
        assertEquals(List.of(), codeArtifact.listDomains(request -> { }).domains());

        assertEquals(usable, create(DOMAIN, usable.substring(usable.lastIndexOf('/') + 1)));
    }

    // Catches: the AWS managed key of CodeArtifact, named by the caller, looked up as if it were the account's own.
    @Test
    void aDomainOnTheAwsManagedKeyReportsItHoweverItIsNamed() {
        String alias = "arn:aws:kms:us-east-1:" + account + ":alias/aws/codeartifact";
        assertEquals(List.of(alias, alias, alias),
                List.of(create("unnamed", null), create("named", "alias/aws/codeartifact"), create("by-arn", alias)));
        assertEquals(List.of(alias, alias, alias),
                codeArtifact.listDomains(request -> { }).domains().stream().map(DomainSummary::encryptionKey).toList());
        codeArtifact.deleteDomain(request -> request.domain("named"));
    }

    private String key() {
        return kms.createKey().keyMetadata().arn();
    }

    private String create(String domain, String key) {
        return codeArtifact.createDomain(request -> request.domain(domain).encryptionKey(key)).domain()
                .encryptionKey();
    }

    private String described(String domain) {
        return codeArtifact.describeDomain(request -> request.domain(domain)).domain().encryptionKey();
    }

    private List<GrantListEntry> grants(String key) {
        return kms.listGrants(request -> request.keyId(key)).grants();
    }

    private String arn(String domain) {
        return "arn:aws:codeartifact:us-east-1:" + account + ":domain/" + domain;
    }
}
