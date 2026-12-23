package io.floci.aws.services.ssoadmin;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.ssoadmin.model.ApplicationAccessScope;
import io.floci.aws.services.ssoadmin.model.ApplicationAssignment;
import io.floci.aws.services.ssoadmin.model.ApplicationAuthenticationMethod;
import io.floci.aws.services.ssoadmin.model.ApplicationGrant;
import io.floci.aws.services.ssoadmin.model.Assignment;
import io.floci.aws.services.ssoadmin.model.AssignmentDeletionOperation;
import io.floci.aws.services.ssoadmin.model.AssignmentOperation;
import io.floci.aws.services.ssoadmin.model.InstanceAccessControlAttributeConfiguration;
import io.floci.aws.services.ssoadmin.model.InstanceUpdateState;
import io.floci.aws.services.ssoadmin.model.PermissionSet;
import io.floci.aws.services.ssoadmin.model.PermissionSetProvisioning;
import io.floci.aws.services.ssoadmin.model.PermissionSetProvisioningOperation;
import io.floci.aws.services.ssoadmin.model.RegionMetadata;
import io.floci.aws.services.ssoadmin.model.SsoApplication;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import io.floci.aws.services.ssoadmin.model.TrustedTokenIssuer;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What closing an account leaves in Identity Store, which keeps every store's users, groups and
 * memberships under one shared partition that no account's storage purge reaches.
 */
class SsoAdminServiceAccountPurgeTest {

    private static final String DEFAULT_ACCOUNT = "999999999999";
    private static final String CLOSING = "111111111111";
    private static final String OTHER = "222222222222";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private IdentityStoreService identityStoreService;

    @BeforeEach
    void setUp() {
        identityStoreService = Mockito.mock(IdentityStoreService.class);
    }

    private SsoAdminService serviceOver(StorageBackend<String, SsoInstance> instances) {
        return new SsoAdminService(
                new InMemoryStorage<String, PermissionSet>(),
                new InMemoryStorage<String, Assignment>(),
                new InMemoryStorage<String, AssignmentOperation>(),
                new InMemoryStorage<String, AssignmentDeletionOperation>(),
                new InMemoryStorage<String, PermissionSetProvisioning>(),
                new InMemoryStorage<String, PermissionSetProvisioningOperation>(),
                new InMemoryStorage<String, RegionMetadata>(),
                new InMemoryStorage<String, SsoApplication>(),
                new InMemoryStorage<String, SsoApplication>(),
                new InMemoryStorage<String, String>(),
                new InMemoryStorage<String, ApplicationAssignment>(),
                new InMemoryStorage<String, ApplicationAccessScope>(),
                new InMemoryStorage<String, Boolean>(),
                new InMemoryStorage<String, ApplicationAuthenticationMethod>(),
                new InMemoryStorage<String, ApplicationGrant>(),
                new InMemoryStorage<String, String>(),
                new InMemoryStorage<String, Map<String, String>>(),
                instances,
                new InMemoryStorage<String, InstanceUpdateState>(),
                new InMemoryStorage<String, String>(),
                new InMemoryStorage<String, Boolean>(),
                new InMemoryStorage<String, InstanceAccessControlAttributeConfiguration>(),
                new InMemoryStorage<String, TrustedTokenIssuer>(),
                new InMemoryStorage<String, TrustedTokenIssuer>(),
                new InMemoryStorage<String, String>(),
                identityStoreService,
                Mockito.mock(OrganizationsService.class),
                DEFAULT_ACCOUNT,
                "us-east-1",
                Clock.systemUTC(),
                Mockito.mock(SsoPermissionSetRoleProvisioner.class, Mockito.RETURNS_MOCKS),
                new SsoAdminRequestContext());
    }

    private static SsoInstance instanceOf(String accountId, String identityStoreId) {
        return new SsoInstance("arn:aws:sso:::instance/ssoins-" + accountId, identityStoreId,
                "instance-" + accountId, accountId, "us-east-1", 0L, "ACTIVE", null, true,
                new LinkedHashMap<>());
    }

    @Test
    void purgeAccount_accountInstance_dropsItsIdentityStore() {
        AccountAwareStorageBackend<SsoInstance> instances =
                AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        AccountAwareStorageBackend.putInAccount(instances, CLOSING, CLOSING,
                instanceOf(CLOSING, "d-1111111111"));
        SsoAdminService service = serviceOver(instances);

        service.purgeAccount(CLOSING);

        verify(identityStoreService).deleteIdentityStore("d-1111111111");
    }

    @Test
    void purgeAccount_otherAccountsInstances_keepTheirIdentityStores() {
        AccountAwareStorageBackend<SsoInstance> instances =
                AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        AccountAwareStorageBackend.putInAccount(instances, CLOSING, CLOSING,
                instanceOf(CLOSING, "d-1111111111"));
        AccountAwareStorageBackend.putInAccount(instances, OTHER, OTHER,
                instanceOf(OTHER, "d-2222222222"));
        SsoAdminService service = serviceOver(instances);

        service.purgeAccount(CLOSING);

        verify(identityStoreService).deleteIdentityStore("d-1111111111");
        verify(identityStoreService, never()).deleteIdentityStore("d-2222222222");
    }

    @Test
    void purgeAccount_seededInstance_leavesTheSharedIdentityStore() {
        AccountAwareStorageBackend<SsoInstance> instances =
                AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        SsoAdminService service = serviceOver(instances);
        service.ensureBootstrapInstance(DEFAULT_ACCOUNT, "us-east-1");
        assertTrue(service.hasIdentityStore(service.getIdentityStoreId()));

        service.purgeAccount(DEFAULT_ACCOUNT);

        verify(identityStoreService, never()).deleteIdentityStore(anyString());
    }

    @Test
    void purgeAccount_accountWithNoInstance_dropsNothing() {
        SsoAdminService service = serviceOver(AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT));

        service.purgeAccount(CLOSING);

        verify(identityStoreService, never()).deleteIdentityStore(anyString());
    }

    @Test
    void purgeAccount_runAgain_dropsTheStoreAgain() {
        AccountAwareStorageBackend<SsoInstance> instances =
                AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        AccountAwareStorageBackend.putInAccount(instances, CLOSING, CLOSING,
                instanceOf(CLOSING, "d-1111111111"));
        SsoAdminService service = serviceOver(instances);

        service.purgeAccount(CLOSING);
        service.purgeAccount(CLOSING);

        verify(identityStoreService, times(2)).deleteIdentityStore("d-1111111111");
    }

    @Test
    void purgeAccount_instanceCreatedThroughTheService_dropsItsIdentityStore() {
        StorageBackend<String, SsoInstance> instances = new InMemoryStorage<>();
        SsoAdminService service = serviceOver(instances);
        SsoInstance created = service.createInstance(mapper.createObjectNode(), CLOSING, "us-east-1");

        service.purgeAccount(CLOSING);

        verify(identityStoreService).deleteIdentityStore(created.identityStoreId());
    }
}
