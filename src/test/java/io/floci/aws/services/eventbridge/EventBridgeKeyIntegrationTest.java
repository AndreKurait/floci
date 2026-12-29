package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeyMetadata;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What becomes of the customer managed key an event bus, an archive or a connection is given with IAM enforcement off:
 * a key that is not symmetric is refused, and an event bus's alias has to name a key. AWS's emulator evaluation suite
 * records both for an event bus. A symmetric key is taken whatever its policy or its state is.
 */
@QuarkusTest
class EventBridgeKeyIntegrationTest {

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(790000000000L, 799999999999L));
    private final String name = uniqueName("keyed");
    private EventBridgeClient events;
    private KmsClient kms;

    @BeforeEach
    void open() {
        events = AwsTestClients.create(EventBridgeClient.builder(), account, Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void deleteWhatWasMade() {
        EventBridgeKeyRequest.deleteAll(events);
        events.close();
        kms.close();
    }

    // Catches: a key that can't make data keys taken, by its ARN or by an alias, or something made or changed with it.
    @ParameterizedTest
    @EnumSource
    void aKeyThatIsNotSymmetricIsRefused(EventBridgeKeyRequest request) {
        request.prepare(events, name);
        String rsa = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
        String hmac = kms.createKey(create -> create.keySpec(KeySpec.HMAC_256)
                .keyUsage(KeyUsageType.GENERATE_VERIFY_MAC)).keyMetadata().arn();
        String alias = "alias/" + name;
        kms.createAlias(create -> create.aliasName(alias).targetKeyId(rsa));
        String aliasArn = "arn:aws:kms:us-east-1:" + account + ":" + alias;
        for (List<String> given : List.of(List.of(rsa, rsa), List.of(hmac, hmac), List.of(alias, aliasArn),
                List.of(aliasArn, aliasArn))) {
            assertRefused(request, given.getFirst(), "Parameter " + given.getLast()
                    + " is not valid. Reason: Specified KMS Key is not symmetric.");
        }
    }

    // Catches: an event bus given an alias that names no key, or an archive or a connection now refused for one.
    @ParameterizedTest
    @EnumSource
    void anEventBusTakesNoAliasThatNamesNoKey(EventBridgeKeyRequest request) {
        request.prepare(events, name);
        String alias = "alias/" + name;
        if (ofEventBus(request)) {
            assertRefused(request, alias, "Parameter Alias arn:aws:kms:us-east-1:" + account + ":" + alias
                    + " is not found. is not valid.");
            kms.createAlias(create -> create.aliasName(alias)
                    .targetKeyId(kms.createKey().keyMetadata().keyId()));
        }
        request.send(events, name, alias);
        assertEquals(ofEventBus(request) ? "arn:aws:kms:us-east-1:" + account + ":" + alias : alias,
                request.keyOf(events, name));
    }

    // Catches: an event bus that reports the ID or the alias it was given and not the ARN, as AWS's emulator evaluation
    // suite records it.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_EVENT_BUS", "UPDATE_EVENT_BUS"})
    void anEventBusReportsTheArnOfItsKey(EventBridgeKeyRequest request) {
        request.prepare(events, name);
        KeyMetadata key = kms.createKey().keyMetadata();
        request.send(events, name, key.keyId());
        assertEquals(key.arn(), request.keyOf(events, name));
    }

    // Catches: an empty identifier that leaves an event bus its key, or one that is kept by a key gone since.
    @Test
    void anEmptyIdentifierTakesTheKeyOffAnEventBus() {
        String alias = "alias/" + name;
        kms.createAlias(create -> create.aliasName(alias).targetKeyId(kms.createKey().keyMetadata().keyId()));
        EventBridgeKeyRequest.CREATE_EVENT_BUS.send(events, name, alias);
        kms.deleteAlias(delete -> delete.aliasName(alias));

        assertNull(events.updateEventBus(update -> update.name(name).description("orders").kmsKeyIdentifier(""))
                .kmsKeyIdentifier());
        assertNull(EventBridgeKeyRequest.UPDATE_EVENT_BUS.keyOf(events, name));
        assertEquals("orders", events.describeEventBus(read -> read.name(name)).description());
    }

    // Catches: a check of the key's state or its policy where no AWS source has one for enforcement off.
    @ParameterizedTest
    @EnumSource
    void aSymmetricKeyIsTakenAsItIs(EventBridgeKeyRequest request) {
        request.prepare(events, name);
        String key = kms.createKey().keyMetadata().arn();
        kms.disableKey(disable -> disable.keyId(key));
        request.send(events, name, key);
        assertEquals(key, request.keyOf(events, name));
    }

    // Catches: a key identifier of a shape the API doesn't take stored as it is.
    @ParameterizedTest
    @EnumSource
    void anIdentifierOutsideItsPatternIsRefused(EventBridgeKeyRequest request) {
        request.prepare(events, name);
        assertRefused(request, "alias/orders key!", "1 validation error detected: Value 'alias/orders key!' at "
                + "'kmsKeyIdentifier' failed to satisfy constraint: Member must satisfy regular expression pattern: "
                + "^[a-zA-Z0-9_\\-/:]*$");
    }

    private static boolean ofEventBus(EventBridgeKeyRequest request) {
        return request == EventBridgeKeyRequest.CREATE_EVENT_BUS || request == EventBridgeKeyRequest.UPDATE_EVENT_BUS;
    }

    private void assertRefused(EventBridgeKeyRequest request, String key, String message) {
        EventBridgeException refused = assertThrows(EventBridgeException.class, () -> request.send(events, name, key));
        assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
        switch (request) {
            case CREATE_EVENT_BUS, CREATE_ARCHIVE, CREATE_CONNECTION -> assertFalse(request.isMade(events, name));
            default -> assertNull(request.keyOf(events, name));
        }
    }
}
