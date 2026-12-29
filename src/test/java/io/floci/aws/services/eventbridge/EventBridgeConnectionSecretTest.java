package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.EventBridgeKeyAccess.KeyUse;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.util.List;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The secret of a connection where the connection, the secret or its key isn't as EventBridge left it. */
class EventBridgeConnectionSecretTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FIRST = apiKey("first");
    private static final String SECOND = apiKey("second");

    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final FailingStorage connections = new FailingStorage();
    private KmsService kms;
    private SecretsManagerService secrets;
    private EventBridgeService service;

    @BeforeEach
    void setUp() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().secretsmanager().defaultRecoveryWindowDays()).thenReturn(30);
        kms = new KmsService(storage, regions);
        secrets = new SecretsManagerService(storage, config, regions, null, JacksonConfig.jsonMapper(), kms);
        @SuppressWarnings("unchecked")
        Instance<ConnectionSecrets> connectionSecrets = mock(Instance.class);
        when(connectionSecrets.isResolvable()).thenReturn(true);
        when(connectionSecrets.get()).thenReturn(new ConnectionSecrets(secrets, JacksonConfig.jsonMapper()));
        service = new EventBridgeService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), connections,
                new InMemoryStorage<>(), regions, JacksonConfig.jsonMapper(), null, null, null, null, null, null, null,
                connectionSecrets, Clock.systemUTC(), allowServiceRoles());
    }

    // The value of an API_KEY connection is the one AWS's own evaluation suite records.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            """
            API_KEY | {"ApiKeyAuthParameters":{"ApiKeyName":"x-key","ApiKeyValue":"v"}}\
             | {"api_key_name":"x-key","api_key_value":"v"}""",
            """
            BASIC | {"BasicAuthParameters":{"Username":"u","Password":"p"}}\
             | {"username":"u","password":"p"}""",
            """
            OAUTH_CLIENT_CREDENTIALS | {"OAuthParameters":{"ClientParameters":{"ClientID":"c","ClientSecret":"s"},\
            "AuthorizationEndpoint":"https://id.example.com","HttpMethod":"POST"}}\
             | {"client_id":"c","client_secret":"s","authorization_endpoint":"https://id.example.com",\
            "http_method":"POST"}""",
            """
            API_KEY | {"ApiKeyAuthParameters":{"ApiKeyName":"x-key","ApiKeyValue":"v"},"InvocationHttpParameters":\
            {"HeaderParameters":[{"Key":"X-Tenant","Value":"Acme","IsValueSecret":true}]}}\
             | {"api_key_name":"x-key","api_key_value":"v","invocation_http_parameters":\
            {"header_parameters":[{"key":"X-Tenant","value":"Acme","is_value_secret":true}]}}"""})
    void theSecretHoldsWhatTheConnectionSignsInWith(String type, String parameters, String value) {
        Connection made = service.createConnection("orders", null, type, parameters, null, null, KeyUse.UNASKED,
                REGION);

        assertEquals(value, valueOf(made));
        assertEquals("events", secret(made).getOwningService());
    }

    // Catches: a refused or repeated request that leaves a second secret behind, or a version nothing changed for.
    @Test
    void onlyAnotherValueMakesAnotherVersion() {
        Connection made = create(null);
        assertThrows(AwsException.class, () -> create(null));
        update(null, "another description", null);
        assertEquals(1, secret(made).getVersions().size());

        Connection updated = update(SECOND, null, null);

        assertEquals(made.getSecretArn(), updated.getSecretArn());
        assertEquals(2, secret(made).getVersions().size());
        assertEquals(1, everySecret().size());
        assertTrue(valueOf(made).contains("second"));
    }

    // Catches: a secret left behind by a connection that wasn't stored.
    @Test
    void aConnectionThatIsNotStoredLeavesNoSecret() {
        connections.failing = true;

        assertThrows(IllegalStateException.class, () -> create(null));

        assertEquals(List.of(), everySecret());
    }

    // Catches: a connection of an earlier version of Floci, or one whose secret somebody scheduled for deletion, that
    // can't be changed or deleted any more.
    @Test
    void anUpdateMakesTheSecretAConnectionLacks() {
        Connection older = create(null);
        secrets.deleteSecret(older.getSecretArn(), null, true, REGION);

        Connection updated = update(null, "another description", null);

        assertNotEquals(older.getSecretArn(), updated.getSecretArn());
        assertTrue(valueOf(updated).contains("first"));

        secrets.deleteSecret(updated.getSecretArn(), 7, false, REGION);
        assertNotEquals(updated.getSecretArn(), update(SECOND, null, null).getSecretArn());
        service.deleteConnection("orders", REGION);
        assertEquals(List.of(updated.getSecretArn()), everySecret().stream().map(Secret::getArn).toList());

        create(null);
        secrets.deleteSecret(service.describeConnection("orders", REGION).getSecretArn(), null, true, REGION);
        service.deleteConnection("orders", REGION);
        assertThrows(AwsException.class, () -> service.describeConnection("orders", REGION));
    }

    // Catches: a secret that isn't EventBridge's written or deleted with the connection whose record names it.
    @Test
    void aSecretOfAnotherOwnerStays() {
        Connection made = create(null);
        secrets.deleteSecret(made.getSecretArn(), null, true, REGION);
        String own = secrets.createSecret("somebodys", "own value", null, null, null, List.of(), REGION).getArn();
        made.setSecretArn(own);
        connections.put(connections.keys().iterator().next(), made);

        assertNotEquals(own, update(SECOND, null, null).getSecretArn());
        made.setSecretArn(own);
        connections.put(connections.keys().iterator().next(), made);
        service.deleteConnection("orders", REGION);

        assertEquals("own value", secrets.getSecretValue(own, null, null, REGION).getSecretString());
    }

    // Catches: a connection refused, or its new value lost, for a key EventBridge takes and Secrets Manager can't use.
    @Test
    void aKeySecretsManagerCannotUseIsLeftOutOfTheSecret() {
        Connection made = create("alias/none");
        assertEquals("alias/none", made.getKmsKeyIdentifier());
        assertNull(secret(made).getKmsKeyId());

        String key = kms.createKey("orders", REGION).getArn();
        update(SECOND, null, key);
        assertEquals(key, secret(made).getKmsKeyId());

        String disabled = kms.createKey("disabled", REGION).getArn();
        kms.disableKey(disabled, REGION);
        assertEquals(disabled, update(apiKey("third"), null, disabled).getKmsKeyIdentifier());
        assertEquals(key, secret(made).getKmsKeyId());
        assertTrue(valueOf(made).contains("third"));
    }

    private Connection create(String key) {
        return service.createConnection("orders", null, "API_KEY", FIRST, null, key, KeyUse.UNASKED, REGION);
    }

    private Connection update(String parameters, String description, String key) {
        return service.updateConnection("orders", description, null, parameters, null, key, KeyUse.UNASKED, REGION);
    }

    private Secret secret(Connection connection) {
        return secrets.describeSecret(connection.getSecretArn(), REGION);
    }

    private String valueOf(Connection connection) {
        return secrets.getSecretValue(connection.getSecretArn(), null, null, REGION).getSecretString();
    }

    private List<Secret> everySecret() {
        return secrets.listSecrets(REGION, List.of(), true);
    }

    private static String apiKey(String value) {
        return "{\"ApiKeyAuthParameters\":{\"ApiKeyName\":\"x-key\",\"ApiKeyValue\":\"" + value + "\"}}";
    }

    private static final class FailingStorage extends InMemoryStorage<String, Connection> {
        private boolean failing;

        @Override
        public void put(String key, Connection connection) {
            if (failing) {
                throw new IllegalStateException("The store is closed");
            }
            super.put(key, connection);
        }
    }
}
