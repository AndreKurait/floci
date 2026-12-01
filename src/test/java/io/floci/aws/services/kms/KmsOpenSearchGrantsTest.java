package io.floci.aws.services.kms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class KmsOpenSearchGrantsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111122223333";
    private static final String DOMAIN = "arn:aws:es:us-east-1:111122223333:domain/encrypted";
    private static final String PRINCIPAL = "es.us-east-1.amazonaws.com";

    private KmsService kms;
    private IamEnforcementFilter authorization;
    private KmsOpenSearchGrants service;

    @BeforeEach
    void setUp() {
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        kms = new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                regions, new SecureRandom());
        authorization = mock(IamEnforcementFilter.class);
        service = new KmsOpenSearchGrants(kms, regions, authorization);
    }

    @Test
    void nativeServiceUsesDefaultManagedKeyWithRegionalPrincipalAndDomainConstraint() {
        KmsGrant grant = service.create(null, DOMAIN, REGION);
        assertNotNull(grant.getGrantId());
        assertEquals("AWS", kms.describeKey(grant.getKeyArn(), REGION).getKeyManager());
        assertEquals(PRINCIPAL, grant.getGranteePrincipal());
        assertEquals(PRINCIPAL, grant.getRetiringPrincipal());
        assertEquals(List.of("Decrypt", "Encrypt", "GenerateDataKey", "GenerateDataKeyWithoutPlaintext",
                "CreateGrant", "DescribeKey"), grant.getOperations());
        assertEquals(Map.of("EncryptionContextSubset", Map.of("domainARN", DOMAIN)), grant.getConstraints());
        Map<String, List<String>> context = Map.of(
                "aws:ViaAWSService", List.of("true"),
                "kms:ViaService", List.of(PRINCIPAL),
                "kms:CallerAccount", List.of(ACCOUNT),
                "kms:GrantIsForAWSResource", List.of("true"),
                "kms:GranteePrincipal", List.of(PRINCIPAL),
                "kms:RetiringPrincipal", List.of(PRINCIPAL),
                "kms:GrantOperations", grant.getOperations(),
                "kms:GrantConstraintType", List.of("EncryptionContextSubset"));
        verify(authorization).authorizeDelegatedResource("kms:DescribeKey", grant.getKeyArn(), context);
        verify(authorization).authorizeDelegatedResource("kms:CreateGrant", grant.getKeyArn(), context);
    }

    @Test
    void directCallIsStillDeniedEvenWithTheServicePrincipalAndOwningAccount() {
        String key = kms.describeKey("alias/aws/es", REGION).getArn();
        AwsException error = assertThrows(AwsException.class,
                () -> kms.createGrant(key, PRINCIPAL, List.of("Decrypt"), REGION));
        assertEquals("AccessDeniedException", error.getErrorCode());
        assertEquals(List.of(), kms.listGrants(key, REGION, null, null, null, null).get("Grants"));
    }

    @Test
    void serviceCannotGrantOnAnotherServicesManagedKey() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.create("alias/aws/ebs", DOMAIN, REGION));
        assertEquals("AccessDeniedException", error.getErrorCode());
        assertEquals(List.of(), kms.listGrants("alias/aws/ebs", REGION, null, null, null, null).get("Grants"));
    }

    @Test
    void foreignAccountRegionPartitionAndServiceAreRejectedBeforeAuthorization() {
        for (String domain : List.of(
                "arn:aws:es:us-east-1:444455556666:domain/encrypted",
                "arn:aws:es:us-west-2:111122223333:domain/encrypted",
                "arn:aws-cn:es:us-east-1:111122223333:domain/encrypted",
                "arn:aws:s3:us-east-1:111122223333:domain/encrypted")) {
            assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                    () -> service.create(null, domain, REGION)).getErrorCode());
        }
        verifyNoInteractions(authorization);
    }

    @Test
    void delegatedPermissionDenialLeavesNoGrant() {
        String key = kms.describeKey("alias/aws/es", REGION).getArn();
        doThrow(new AwsException("AccessDeniedException", "Denied by caller policy", 400))
                .when(authorization).authorizeDelegatedResource(eq("kms:CreateGrant"), eq(key), anyMap());
        assertThrows(AwsException.class, () -> service.create(null, DOMAIN, REGION));
        assertEquals(List.of(), kms.listGrants(key, REGION, null, null, null, null).get("Grants"));
    }

    @Test
    void customerManagedKeyUsesTheSameDelegatedAuthorizationAndConstraints() {
        String key = kms.createKey("domain key", REGION).getArn();
        KmsGrant grant = service.create(key, DOMAIN, REGION);
        assertEquals(key, grant.getKeyArn());
        verify(authorization).authorizeDelegatedResource(eq("kms:CreateGrant"), eq(key), anyMap());
        assertEquals(Map.of("EncryptionContextSubset", Map.of("domainARN", DOMAIN)), grant.getConstraints());
    }

    @Test
    void retirementIsIdempotentAndCannotRetireAnotherDomainsGrant() {
        KmsGrant grant = service.create(null, DOMAIN, REGION);
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> service.retire(grant.getKeyArn(), grant.getGrantId(), DOMAIN + "-other", REGION))
                .getErrorCode());
        assertEquals(1, ((List<?>) kms.listGrants(grant.getKeyArn(), REGION, null, null, null, null)
                .get("Grants")).size());
        service.retire(grant.getKeyArn(), grant.getGrantId(), DOMAIN, REGION);
        service.retire(grant.getKeyArn(), grant.getGrantId(), DOMAIN, REGION);
        assertEquals(List.of(), kms.listGrants(grant.getKeyArn(), REGION, null, null, null, null).get("Grants"));
    }

    @Test
    void managedPolicyRestrictsGrantCreationToOwningServiceAndAccount() throws Exception {
        JsonNode policy = new ObjectMapper().readTree((String) kms.getKeyPolicy("alias/aws/es", REGION).get("Policy"));
        JsonNode direct = policy.path("Statement").get(0);
        assertEquals("arn:aws:iam::111122223333:root", direct.path("Principal").path("AWS").asText());
        assertTrue(direct.path("Action").toString().contains("kms:Describe*"));
        assertTrue(!direct.path("Action").toString().contains("kms:*"));
        JsonNode delegated = policy.path("Statement").get(1);
        assertEquals(ACCOUNT, delegated.path("Condition").path("StringEquals").path("kms:CallerAccount").asText());
        assertEquals(PRINCIPAL, delegated.path("Condition").path("StringEquals").path("kms:ViaService").asText());
        assertTrue(delegated.path("Action").toString().contains("kms:CreateGrant"));
        assertEquals("es.amazonaws.com", policy.path("Statement").get(2).path("Principal").path("Service").asText());
    }

    @Test
    void serviceGrantKeepsPartitionArnsAndUniversalRegionalServicePrincipal() {
        RegionResolver regions = new RegionResolver("cn-north-1", ACCOUNT);
        KmsService china = new KmsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                regions, new SecureRandom());
        KmsGrant grant = new KmsOpenSearchGrants(china, regions, authorization).create(null,
                "arn:aws-cn:es:cn-north-1:111122223333:domain/encrypted", "cn-north-1");
        assertTrue(grant.getKeyArn().startsWith("arn:aws-cn:kms:cn-north-1:"));
        assertEquals("es.cn-north-1.amazonaws.com", grant.getGranteePrincipal());
    }
    @Test
    void asymmetricAndMacKeysCannotBackDomainEncryption() {
        for (String spec : List.of("RSA_2048", "HMAC_256")) {
            String usage = spec.startsWith("HMAC") ? "GENERATE_VERIFY_MAC" : "ENCRYPT_DECRYPT";
            String key = kms.createKey("unsupported domain key", usage, spec, null, Map.of(), REGION).getArn();
            assertEquals("InvalidKeyUsageException", assertThrows(AwsException.class,
                    () -> service.create(key, DOMAIN, REGION)).getErrorCode());
            assertEquals(List.of(), kms.listGrants(key, REGION, null, null, null, null).get("Grants"));
        }
        verifyNoInteractions(authorization);
    }

    @Test
    void disabledKeyLeavesNoGrant() {
        String key = kms.createKey("disabled domain key", REGION).getArn();
        kms.disableKey(key, REGION);
        assertEquals("DisabledException", assertThrows(AwsException.class,
                () -> service.create(key, DOMAIN, REGION)).getErrorCode());
        assertEquals(List.of(), kms.listGrants(key, REGION, null, null, null, null).get("Grants"));
        verifyNoInteractions(authorization);
    }

    @Test
    void legacyManagedPolicyIsReadAsTheServicePolicyWithoutRewritingStoredState() {
        KmsKey key = kms.describeKey("alias/aws/es", REGION);
        String legacy = kms.buildDefaultKeyPolicy();
        key.setPolicy(legacy);
        String effective = (String) kms.getKeyPolicy(key.getArn(), REGION).get("Policy");
        assertEquals(effective, kms.findKeyPolicy(key.getArn()).orElseThrow());
        assertEquals(effective, kms.findKeyPolicyMaterial(key.getArn()).orElseThrow().policy());
        assertTrue(effective.contains("kms:ViaService"));
        assertEquals(legacy, key.getPolicy());
    }

}
