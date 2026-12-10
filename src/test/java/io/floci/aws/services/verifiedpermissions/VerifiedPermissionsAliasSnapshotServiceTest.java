package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.verifiedpermissions.model.PolicyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class VerifiedPermissionsAliasSnapshotServiceTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ALIAS = "policy-store-alias/snapshot";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RequestContext context = new RequestContext();
    private VerifiedPermissionsService service;
    private VerifiedPermissionsStoredResourceArns resources;
    private PolicyStore first;
    private PolicyStore second;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        service = new VerifiedPermissionsService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), resolver, mapper, mock(KmsService.class),
                mock(CedarSidecarClient.class), context);
        resources = new VerifiedPermissionsStoredResourceArns(service, resolver);
        first = store(REGION);
        second = store(REGION);
    }

    @ParameterizedTest
    @ValueSource(ints = {151, 152, 200})
    void overlongAliasesKeepValidationErrorsAfterAnAbsentAuthorizationLookup(int length) {
        String prefix = "policy-store-alias/";
        String alias = prefix + "x".repeat(length - prefix.length());
        assertEquals(Optional.empty(), resources.findInAccount("policy-store", List.of(alias), ACCOUNT, REGION));

        AwsException error = assertThrows(AwsException.class, () -> service.getPolicyStore(alias, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("aliasName does not satisfy the required constraints.", error.getMessage());
    }

    @Test
    void longestValidAliasRetainsItsAuthorizedTarget() {
        String prefix = "policy-store-alias/";
        String alias = prefix + "x".repeat(150 - prefix.length());
        service.createAlias(mapper.createObjectNode().put("aliasName", alias)
                .put("policyStoreId", first.policyStoreId()), REGION);
        assertEquals(Optional.of(first.arn()), resources.findInAccount("policy-store", List.of(alias), ACCOUNT, REGION));
        service.deleteAlias(mapper.createObjectNode().put("aliasName", alias).put("deletionMode", "HardDelete"), REGION);
        service.createAlias(mapper.createObjectNode().put("aliasName", alias)
                .put("policyStoreId", second.policyStoreId()), REGION);

        assertEquals(first.policyStoreId(), service.getPolicyStore(alias, REGION).policyStoreId());
    }

    @Test
    void rebindCannotRedirectAuthorizedRead() {
        alias(first, REGION);
        assertEquals(Optional.of(first.arn()), lookup(REGION));
        rebind(second, REGION);

        assertEquals(first.policyStoreId(), service.getPolicyStore(ALIAS, REGION).policyStoreId());
    }

    @Test
    void rebindCannotRedirectAuthorizedWrite() {
        alias(first, REGION);
        lookup(REGION);
        rebind(second, REGION);
        service.updatePolicyStore(mapper.createObjectNode().put("policyStoreId", ALIAS)
                .put("description", "authorized").set("validationSettings", mapper.createObjectNode().put("mode", "OFF")), REGION);
        assertEquals("authorized", service.getPolicyStore(first.policyStoreId(), REGION).description());
        assertNull(service.getPolicyStore(second.policyStoreId(), REGION).description());
    }

    @Test
    void repeatedBatchLookupsKeepTheFirstResolution() {
        alias(first, REGION);
        assertEquals(Optional.of(first.arn()), lookup(REGION));
        rebind(second, REGION);
        assertEquals(Optional.of(first.arn()), lookup(REGION));
        assertEquals(first.policyStoreId(), service.getPolicyStore(ALIAS, REGION).policyStoreId());
    }

    @Test
    void missingAliasCannotAppearAfterAuthorization() {
        assertEquals(Optional.empty(), lookup(REGION));
        alias(second, REGION);
        assertEquals(Optional.empty(), lookup(REGION));
        assertNotFound();
    }

    @Test
    void softDeletedAliasCannotBeRecreatedAfterAuthorization() {
        alias(first, REGION);
        service.deleteAlias(mapper.createObjectNode().put("aliasName", ALIAS), REGION);
        assertEquals(Optional.empty(), lookup(REGION));
        rebind(second, REGION);
        assertNotFound();
    }

    @Test
    void deletedAuthorizedStoreCannotBeReplacedByAnotherTarget() {
        alias(first, REGION);
        lookup(REGION);
        service.deletePolicyStore(first.policyStoreId(), REGION);
        alias(second, REGION);
        assertNotFound();
    }

    @Test
    void unchangedAliasAndDirectStoreIdsStillResolve() {
        alias(first, REGION);
        lookup(REGION);
        assertEquals(first.policyStoreId(), service.getPolicyStore(ALIAS, REGION).policyStoreId());
        assertEquals(second.policyStoreId(), service.getPolicyStore(second.policyStoreId(), REGION).policyStoreId());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.deletePolicyStore(ALIAS, REGION)).getErrorCode());
    }

    @Test
    void withoutAuthorizationLookupTheAliasUsesItsCurrentTarget() {
        alias(first, REGION);
        rebind(second, REGION);
        assertEquals(second.policyStoreId(), service.getPolicyStore(ALIAS, REGION).policyStoreId());
    }

    @Test
    void nextRequestResolvesTheNewTarget() {
        alias(first, REGION);
        lookup(REGION);
        rebind(second, REGION);
        context.setAuthorizedSnapshot(null);
        assertEquals(Optional.of(second.arn()), lookup(REGION));
        assertEquals(second.policyStoreId(), service.getPolicyStore(ALIAS, REGION).policyStoreId());
    }

    @Test
    void regionSnapshotsAreIndependent() {
        String otherRegion = "us-west-2";
        PolicyStore other = store(otherRegion);
        alias(first, REGION);
        alias(other, otherRegion);
        lookup(REGION);
        assertEquals(Optional.of(other.arn()), lookup(otherRegion));
        assertEquals(other.policyStoreId(), service.getPolicyStore(ALIAS, otherRegion).policyStoreId());
    }

    @Test
    void anotherAccountsMissingAliasDoesNotPoisonTheOwnerLookup() {
        alias(first, REGION);
        assertEquals(Optional.empty(), resources.findInAccount("policy-store", List.of(ALIAS), "222222222222", REGION));
        assertEquals(Optional.of(first.arn()), lookup(REGION));
        assertEquals(first.policyStoreId(), service.getPolicyStore(ALIAS, REGION).policyStoreId());
    }

    @Test
    void differentBatchAliasesRetainIndependentTargets() {
        String otherAlias = "policy-store-alias/other";
        alias(first, REGION);
        service.createAlias(mapper.createObjectNode().put("aliasName", otherAlias)
                .put("policyStoreId", second.policyStoreId()), REGION);
        lookup(REGION);
        assertEquals(Optional.of(second.arn()), resources.findInAccount(
                "policy-store", List.of(otherAlias), ACCOUNT, REGION));
        rebind(second, REGION);
        assertEquals(first.policyStoreId(), service.getPolicyStore(ALIAS, REGION).policyStoreId());
        assertEquals(second.policyStoreId(), service.getPolicyStore(otherAlias, REGION).policyStoreId());
    }

    private Optional<String> lookup(String region) {
        return resources.findInAccount("policy-store", List.of(ALIAS), ACCOUNT, region);
    }

    private void assertNotFound() {
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.getPolicyStore(ALIAS, REGION)).getErrorCode());
    }

    private PolicyStore store(String region) {
        return service.createPolicyStore(mapper.createObjectNode()
                .set("validationSettings", mapper.createObjectNode().put("mode", "OFF")), region);
    }

    private void alias(PolicyStore store, String region) {
        service.createAlias(mapper.createObjectNode().put("aliasName", ALIAS)
                .put("policyStoreId", store.policyStoreId()), region);
    }

    private void rebind(PolicyStore store, String region) {
        service.deleteAlias(mapper.createObjectNode().put("aliasName", ALIAS).put("deletionMode", "HardDelete"), region);
        alias(store, region);
    }
}
