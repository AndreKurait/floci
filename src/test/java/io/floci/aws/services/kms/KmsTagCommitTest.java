package io.floci.aws.services.kms;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.assertWritesReplaceTheMap;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
class KmsTagCommitTest {
    private static final String REGION = "us-east-1";

    private final RefusingStore<KmsKey> keys = new RefusingStore<>();
    private KmsService kms;
    private KmsKey key;

    @BeforeEach
    void setUp() {
        kms = new KmsService(keys, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"));
        key = kms.createKey("tagged", null, tags(), REGION);
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds() {
        assertRefusedWritesLeaveTags(keys::refuse, tags -> kms.tagResource(key.getKeyId(), tags, REGION),
                names -> kms.untagResource(key.getKeyId(), names, REGION), () -> kms.findKeyTags(key.getArn()),
                () -> kms.describeKey(key.getKeyId(), REGION).getTags());
    }

    @Test
    void aWriteReplacesTheMapWhole() {
        assertWritesReplaceTheMap(() -> kms.describeKey(key.getKeyId(), REGION).getTags(),
                tags -> kms.tagResource(key.getKeyId(), tags, REGION),
                names -> kms.untagResource(key.getKeyId(), names, REGION));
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
