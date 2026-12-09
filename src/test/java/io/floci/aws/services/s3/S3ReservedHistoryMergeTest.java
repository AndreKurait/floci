package io.floci.aws.services.s3;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3ReservedHistoryMergeTest {
    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void upstreamReservedHistoryMovesToEncodedKeysWithoutChangingAccount(boolean accountScoped,
                                                                        boolean startup,
                                                                        @TempDir Path directory) {
        InMemoryStorage<String, S3Object> raw = new InMemoryStorage<>();
        StorageBackend<String, S3Object> store = accountScoped
                ? new AccountAwareStorageBackend<>(raw, null, "111111111111") : raw;
        S3Service service = startup ? new S3Service(new InMemoryStorage<>(), store, directory, true) : null;
        String account = accountScoped ? "222222222222/" : "";
        String key = "path/key#v#tail/你好";
        S3Object version = new S3Object();
        version.setBucketName("bucket");
        version.setKey(key);
        version.setVersionId("version-1");
        String upstreamKey = account + "bucket/\0version/" + key + "#v#version-1";
        String encodedKey = account + S3HistoryKeys.key("bucket", key, "version-1");
        raw.put(upstreamKey, version);

        if (startup) {
            service.migrateLegacyVersionHistory();
            service.migrateLegacyVersionHistory();
        } else {
            S3HistoryKeys.migrate(store);
            S3HistoryKeys.migrate(store);
        }

        assertSame(version, raw.get(encodedKey).orElseThrow());
        assertTrue(raw.get(upstreamKey).isEmpty());
        assertEquals(1, raw.keys().size());
    }
}
