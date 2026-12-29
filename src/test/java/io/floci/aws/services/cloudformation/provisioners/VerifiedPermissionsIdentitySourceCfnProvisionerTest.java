package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.verifiedpermissions.CedarSidecarClient;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeys;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsService;
import io.floci.aws.services.verifiedpermissions.model.IdentitySource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An identity source of a stack against the real service, but without the Cedar sidecar: any type name is taken. */
class VerifiedPermissionsIdentitySourceCfnProvisionerTest {

    private static final String TYPE = "AWS::VerifiedPermissions::IdentitySource";
    private static final String REGION = "us-east-1";
    private static final String POOL = "arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_Example";

    private VerifiedPermissionsService service;
    private VerifiedPermissionsIdentitySourceCfnProvisioner provisioner;
    private String store;

    @BeforeEach
    void setUp() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        service = new VerifiedPermissionsService(storage, new RegionResolver(REGION, "000000000000"),
                JacksonConfig.jsonMapper(), mock(VerifiedPermissionsKeys.class), mock(CedarSidecarClient.class), null);
        provisioner = new VerifiedPermissionsIdentitySourceCfnProvisioner(service, CfnResourceAccesses.unchecked(),
                mock(CfnOperationCaller.class));
        store = store();
    }

    @Test
    void theUserPoolsTokensAreTakenAsTheTemplateSays() {
        StackResource created = create(pool(store, "one", ",\"PrincipalEntityType\":\"Demo::User\""));

        IdentitySource source = service.getIdentitySource(store, created.getPhysicalId(), REGION);
        assertEquals("Demo::User", source.principalEntityType());
        assertEquals("one", clientIds(source));
        assertEquals(created.getPhysicalId(), created.getAttributes().get("IdentitySourceId"));
        assertEquals("one", created.getAttributes().get("Details.ClientIds"));
        assertEquals(POOL, created.getAttributes().get("Details.UserPoolArn"));
        assertEquals("https://cognito-idp.us-east-1.amazonaws.com/us-east-1_Example/.well-known/openid-configuration",
                created.getAttributes().get("Details.DiscoveryUrl"));

        provisioner.delete(TYPE, created.getPhysicalId(), REGION);
        assertThrows(AwsException.class, () -> service.getIdentitySource(store, created.getPhysicalId(), REGION));
        provisioner.delete(TYPE, created.getPhysicalId(), REGION);
    }

    @Test
    void anUpdateChangesItInPlaceAndARollbackPutsItBack() {
        JsonNode before = pool(store, "one", ",\"PrincipalEntityType\":\"Demo::User\"");
        StackResource created = create(before);

        StackResource updated = update(created, before, pool(store, "two", ""));

        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        IdentitySource source = service.getIdentitySource(store, updated.getPhysicalId(), REGION);
        assertEquals("two", clientIds(source));
        assertEquals("Demo::User", source.principalEntityType());

        provisioner.rollbackUpdate(updated);
        assertEquals("one", clientIds(service.getIdentitySource(store, updated.getPhysicalId(), REGION)));
        assertEquals("one", updated.getAttributes().get("Details.ClientIds"));
        assertFalse(updated.getAttributes().containsKey(CfnRollback.VERIFIED_PERMISSIONS_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void anotherStoreGetsItsOwnAndTheEarlierGoesWhenTheUpdateCommits() {
        JsonNode before = pool(store, "one", "");
        StackResource created = create(before);
        String other = store();

        StackResource updated = update(created, before, pool(other, "one", ""));

        assertNotEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals(1, service.identitySourcesForStore(other, REGION).size());
        assertEquals(1, service.identitySourcesForStore(store, REGION).size());
        provisioner.completeUpdate(updated);
        assertEquals(0, service.identitySourcesForStore(store, REGION).size());
        // Cloud Control names it with its store.
        provisioner.delete(TYPE, updated.getPhysicalId() + "|" + other, REGION);
        assertEquals(0, service.identitySourcesForStore(other, REGION).size());
    }

    @Test
    void anOpenIdConnectProviderKeepsItsTokenSelection() {
        StackResource created = create(json("{\"PolicyStoreId\":\"" + store + "\",\"Configuration\":{"
                + "\"OpenIdConnectConfiguration\":{\"Issuer\":\"https://id.example.com\",\"EntityIdPrefix\":\"ex\","
                + "\"TokenSelection\":{\"AccessTokenOnly\":{\"Audiences\":[\"api\"],"
                + "\"PrincipalIdClaim\":\"sub\"}}}}}"));

        assertEquals(json("{\"openIdConnectConfiguration\":{\"issuer\":\"https://id.example.com\","
                        + "\"entityIdPrefix\":\"ex\",\"tokenSelection\":{\"accessTokenOnly\":{\"audiences\":[\"api\"],"
                        + "\"principalIdClaim\":\"sub\"}}}}"),
                service.getIdentitySource(store, created.getPhysicalId(), REGION).configuration());
        assertFalse(created.getAttributes().containsKey("Details.UserPoolArn"));
    }

    private String store() {
        return service.createPolicyStore(json("{\"validationSettings\":{\"mode\":\"OFF\"}}"), REGION, null)
                .policyStoreId();
    }

    private static JsonNode pool(String store, String client, String more) {
        return json("{\"PolicyStoreId\":\"" + store + "\",\"Configuration\":{\"CognitoUserPoolConfiguration\":{"
                + "\"UserPoolArn\":\"" + POOL + "\",\"ClientIds\":[\"" + client + "\"]}}" + more + "}");
    }

    private static String clientIds(IdentitySource source) {
        JsonNode ids = source.configuration().path("cognitoUserPoolConfiguration").path("clientIds");
        assertEquals(1, ids.size());
        return ids.get(0).asString();
    }

    private StackResource create(JsonNode props) {
        StackResource resource = ProvisionContexts.resource(TYPE, "Source");
        provisioner.provision(resource, props, standalone(null, null));
        return resource;
    }

    private StackResource update(StackResource created, JsonNode before, JsonNode props) {
        StackResource updated = provisionUpdate(provisioner, created, props,
                standalone(created.getPhysicalId(), before));
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        return updated;
    }
}
