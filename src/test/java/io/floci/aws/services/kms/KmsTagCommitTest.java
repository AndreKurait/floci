package io.floci.aws.services.kms;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kms.model.KmsKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
class KmsTagCommitTest {
    private static final String REGION = "us-east-1";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private KmsService kms;
    private KmsKey key;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, KmsKey> keys = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String id, KmsKey value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the key store refused the write");
                }
                super.put(id, value);
            }
        };
        kms = new KmsService(keys, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"));
        key = kms.createKey("tagged", null, Map.of("env", "prod", "team", "blue"), REGION);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> kms.tagResource(key.getKeyId(), Map.of("env", "dev", "extra", "x"), REGION));

        Map<String, String> seen = viaStoredTags ? kms.findKeyTags(key.getArn())
                : kms.describeKey(key.getKeyId(), REGION).getTags();
        assertEquals(Map.of("env", "prod", "team", "blue"), seen);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> kms.untagResource(key.getKeyId(), List.of("env", "team"), REGION));

        Map<String, String> seen = viaStoredTags ? kms.findKeyTags(key.getArn())
                : kms.describeKey(key.getKeyId(), REGION).getTags();
        assertEquals(Map.of("env", "prod", "team", "blue"), seen);
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds() {
        refuse.set(true);
        assertThrows(IllegalStateException.class,
                () -> kms.tagResource(key.getKeyId(), Map.of("env", "dev"), REGION));
        refuse.set(false);

        kms.tagResource(key.getKeyId(), Map.of("owner", "ops"), REGION);

        assertEquals(Map.of("env", "prod", "team", "blue", "owner", "ops"),
                kms.describeKey(key.getKeyId(), REGION).getTags());
    }

    @Test
    void aTagMapAReaderTookIsNotChangedByALaterWrite() {
        Map<String, String> before = kms.describeKey(key.getKeyId(), REGION).getTags();
        kms.tagResource(key.getKeyId(), Map.of("owner", "ops"), REGION);
        Map<String, String> middle = kms.describeKey(key.getKeyId(), REGION).getTags();
        kms.untagResource(key.getKeyId(), List.of("env"), REGION);

        assertEquals(Map.of("env", "prod", "team", "blue"), before);
        assertEquals(Map.of("env", "prod", "team", "blue", "owner", "ops"), middle);
        assertEquals(Map.of("team", "blue", "owner", "ops"), kms.describeKey(key.getKeyId(), REGION).getTags());
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }

    @Test
    void aSuccessfulWriteIsSeenByTheStoredTagsReaderAndReplacesTheMapWhole() {
        Map<String, String> before = kms.describeKey(key.getKeyId(), REGION).getTags();

        kms.tagResource(key.getKeyId(), Map.of("env", "dev"), REGION);

        assertEquals("dev", kms.findKeyTags(key.getArn()).get("env"));
        assertEquals("prod", before.get("env"));
        assertTrue(kms.describeKey(key.getKeyId(), REGION).getTags() != before);
        assertSame(kms.describeKey(key.getKeyId(), REGION).getTags(), kms.describeKey(key.getKeyId(), REGION).getTags());
    }
}
