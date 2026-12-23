package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.services.kinesis.model.KinesisStream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.kinesis.KinesisResourcePolicyServiceTest.*;
import static org.junit.jupiter.api.Assertions.*;

class KinesisPolicyReviewPersistenceServiceTest {
    @ParameterizedTest
    @MethodSource("io.floci.aws.services.kinesis.KinesisPolicyReviewCases#rejectedPolicies")
    void invalidPolicyCannotMigrateOrChangeOwnerProvenLegacySnapshot(String rejected, @TempDir Path directory)
            throws Exception {
        Path file = directory.resolve("streams.json");
        PersistentStorage<String, KinesisStream> raw = new PersistentStorage<>(file, new TypeReference<>() {});
        raw.load();
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        String arn = regions.buildArn("kinesis", REGION, "stream/legacy");
        KinesisStream legacy = new KinesisStream("legacy", arn);
        legacy.setAccountId(ACCOUNT);
        legacy.setResourcePolicies(Map.of(arn, POLICY));
        legacy.setTags(Map.of("owner", "kept"));
        AccountAwareStorageBackend<KinesisStream> scoped = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        KinesisService service = new KinesisService(scoped, new InMemoryStorage<>(), regions);
        // Stored after the service has started: a start moves each entry it finds to its ARN's account, and what is
        // under test here is that the refused policy itself moves nothing.
        String key = REGION + "::legacy";
        raw.put(key, legacy);
        raw.flush();
        byte[] committed = Files.readAllBytes(file);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String before = mapper.writeValueAsString(legacy);
        AwsException error = assertThrows(AwsException.class, () -> service.putResourcePolicy(arn, rejected, REGION));
        assertEquals("InvalidArgumentException", error.getErrorCode());
        assertSame(legacy, raw.get(key).orElseThrow());
        assertEquals(Set.of(key), raw.keys());
        assertEquals(before, mapper.writeValueAsString(legacy));
        assertArrayEquals(committed, Files.readAllBytes(file));
        raw.flush();
        assertArrayEquals(committed, Files.readAllBytes(file));
        PersistentStorage<String, KinesisStream> reloaded = new PersistentStorage<>(file, new TypeReference<>() {});
        reloaded.load();
        assertEquals(Set.of(key), reloaded.keys());
        assertEquals(before, mapper.writeValueAsString(reloaded.get(key).orElseThrow()));
    }
}
