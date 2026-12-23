package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsCustomKeyStore;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * What the custom key store requests hold to on their way in and give back on their way out: the endpoint a store's
 * proxy is called at is a name over HTTPS and nothing else, the proxy secret never comes back, and each of the six
 * operations is checked as its own action with the caller's account as its one condition key.
 */
class KmsCustomKeyStoreRequestTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_SECRET = "ZYXWVUTSRQPONMLKJIHGFEDCBA9876543210zyxwvut";

    private AccountAwareStorageBackend<KmsCustomKeyStore> stores;
    private XksProxyClient proxy;
    private KmsJsonHandler handler;

    @BeforeEach
    void setUp() {
        stores = AccountAwareStorageBackend.inMemory(ACCOUNT);
        proxy = mock(XksProxyClient.class);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        KmsService kms = new KmsService(new InMemoryStorage<String, KmsKey>(), new InMemoryStorage<String, KmsAlias>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), regions);
        KmsCustomKeyStoreService service = new KmsCustomKeyStoreService(stores, regions, kms,
                new XksCredentialCipher(Optional.empty()), proxy, Runnable::run);
        handler = new KmsJsonHandler(kms, JacksonConfig.jsonMapper(), regions, service);
    }

    private Response handle(String action, ObjectNode request) {
        return handler.handle(action, request, REGION);
    }

    private static ObjectNode createRequest(String endpoint) {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode()
                .put("CustomKeyStoreName", "store")
                .put("CustomKeyStoreType", "EXTERNAL_KEY_STORE")
                .put("XksProxyConnectivity", "PUBLIC_ENDPOINT")
                .put("XksProxyUriEndpoint", endpoint)
                .put("XksProxyUriPath", "/kms/xks/v1");
        request.putObject("XksProxyAuthenticationCredential")
                .put("AccessKeyId", XksTestFixtures.ACCESS_KEY_ID)
                .put("RawSecretAccessKey", XksTestFixtures.SECRET);
        return request;
    }

    /**
     * The model's pattern for the endpoint is {@code ^https://[a-zA-Z0-9.-]+$}: no port, no user, no bracketed
     * literal, no escape and no other scheme, so the call the store's connection makes goes to port 443 of a name.
     */
    @ParameterizedTest
    @ValueSource(strings = {"https://xks.example.com:8443", "https://user@xks.example.com",
            "https://user:secret@xks.example.com", "https://[::1]", "https://[::ffff:127.0.0.1]",
            "https://xks%2eexample.com", "https://xks.example.com/", "https://xks.example.com?x=1",
            "https://xks.example.com#x", "http://xks.example.com", "https://xks.example.com\n", "xks.example.com"})
    void anEndpointThatIsNotANameOverHttpsIsRefusedAndNothingIsStored(String endpoint) {
        AwsException create = assertThrows(AwsException.class,
                () -> handle("CreateCustomKeyStore", createRequest(endpoint)));
        assertEquals("ValidationException", create.getErrorCode());
        assertTrue(create.getMessage().contains("'xksProxyUriEndpoint' failed to satisfy constraint"),
                create.getMessage());
        assertEquals(List.of(), stores.scanForAccount(ACCOUNT, key -> true));

        String id = entity(handle("CreateCustomKeyStore", createRequest("https://xks.example.com")))
                .path("CustomKeyStoreId").asString();
        ObjectNode update = JacksonConfig.jsonMapper().createObjectNode()
                .put("CustomKeyStoreId", id).put("XksProxyUriEndpoint", endpoint);
        AwsException updated = assertThrows(AwsException.class, () -> handle("UpdateCustomKeyStore", update));
        assertEquals("ValidationException", updated.getErrorCode());
        assertEquals("https://xks.example.com",
                stores.scanForAccount(ACCOUNT, key -> true).getFirst().uriEndpoint());
        verifyNoInteractions(proxy);
    }

    /** DescribeCustomKeyStores gives the access key ID of the proxy credential and never its secret, as on AWS. */
    @Test
    void theProxySecretNeverComesBack() {
        Response created = handle("CreateCustomKeyStore", createRequest("https://xks.example.com"));
        String id = entity(created).path("CustomKeyStoreId").asString();
        ObjectNode update = JacksonConfig.jsonMapper().createObjectNode().put("CustomKeyStoreId", id);
        update.putObject("XksProxyAuthenticationCredential")
                .put("AccessKeyId", XksTestFixtures.ACCESS_KEY_ID)
                .put("RawSecretAccessKey", OTHER_SECRET);
        Response updated = handle("UpdateCustomKeyStore", update);
        Response described = handle("DescribeCustomKeyStores", JacksonConfig.jsonMapper().createObjectNode());

        assertEquals(OTHER_SECRET, stores.scanForAccount(ACCOUNT, key -> true).getFirst().sealedSecretAccessKey());
        for (Response response : List.of(created, updated, described)) {
            String body = String.valueOf(response.getEntity());
            assertFalse(body.contains(XksTestFixtures.SECRET), body);
            assertFalse(body.contains(OTHER_SECRET), body);
            assertFalse(body.toLowerCase().contains("secret"), body);
        }
        JsonNode configuration = entity(described).path("CustomKeyStores").path(0).path("XksProxyConfiguration");
        assertEquals(List.of("Connectivity", "AccessKeyId", "UriEndpoint", "UriPath"),
                List.copyOf(configuration.propertyNames()));
        assertEquals(XksTestFixtures.ACCESS_KEY_ID, configuration.path("AccessKeyId").asString());
    }

    /**
     * The Service Authorization Reference gives the six actions no resource type and one condition key,
     * {@code kms:CallerAccount}, the account of the caller. Each is checked as its own action alone: what the KMS
     * developer guide adds for a store's managers belongs to kinds of store Floci refuses as unsupported, the
     * CloudHSM cluster's permissions and, for a VPC endpoint service another account owns,
     * {@code ec2:DescribeVPCEndpointServices}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"CreateCustomKeyStore", "DescribeCustomKeyStores", "UpdateCustomKeyStore",
            "ConnectCustomKeyStore", "DisconnectCustomKeyStore", "DeleteCustomKeyStore"})
    void eachOperationsConditionContextHoldsTheCallersAccount(String operation) {
        Map<String, List<String>> context = IamConditionContextResolver.withGlobalContext(Map.of(), "*", REGION,
                "111122223333", null, "kms:" + operation);

        assertEquals(List.of("111122223333"), context.get("kms:CallerAccount"));
    }

    private static JsonNode entity(Response response) {
        return (JsonNode) response.getEntity();
    }
}
