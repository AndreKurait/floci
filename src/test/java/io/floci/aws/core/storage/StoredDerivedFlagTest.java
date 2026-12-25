package io.floci.aws.core.storage;

import io.floci.aws.services.cloudfront.model.DistributionTenant;
import io.floci.aws.services.cloudhsmv2.model.Cluster;
import io.floci.aws.services.cognito.model.RevokedTokenInfo;
import io.floci.aws.services.ec2.model.CustomerGateway;
import io.floci.aws.services.ses.model.ExportJob;
import io.floci.aws.services.ses.model.SentEmail;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.JsonPointer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * Files in {@code storage/derived-flags} hold one object each as builds stored it that wrote a flag the model computes.
 * The model does not take the flag, and reading such a file must neither fail nor lose anything else in it.
 */
class StoredDerivedFlagTest {

    private static final ObjectMapper MAPPER = StorageJson.mapper();

    @TempDir
    Path directory;

    static Stream<Arguments> files() {
        return Stream.of(
                arguments("cloudfront-distribution-tenants.json", DistributionTenant.class,
                        "/stored/customizations/empty"),
                arguments("cloudhsmv2-clusters.json", Cluster.class, "/stored/readyForActive"),
                arguments("cognito-revoked-tokens.json", RevokedTokenInfo.class, "/stored/expired"),
                arguments("ec2-customer-gateways.json", CustomerGateway.class, "/stored/deleted"),
                arguments("ses-emails.json", SentEmail.class, "/stored/Headers/0/safe"),
                arguments("ses-export-jobs.json", ExportJob.class, "/stored/terminal"));
    }

    @ParameterizedTest
    @MethodSource("files")
    <V> void aFileThatHoldsTheFlagIsReadBackWhole(String file, Class<V> type, String flag) throws IOException {
        PersistentStorage<String, V> store = openWith(original(file), file, type);

        assertFalse(Files.exists(directory.resolve(file + ".corrupt")), "the file was set aside");
        assertEquals(withoutFlag(file, flag), tree(Map.of("stored", store.get("stored").orElseThrow())));
    }

    @ParameterizedTest
    @MethodSource("files")
    <V> void aFileWrittenNowDoesNotHoldTheFlag(String file, Class<V> type, String flag) throws IOException {
        PersistentStorage<String, V> store = openWith(withoutFlag(file, flag), file, type);

        store.put("stored", store.get("stored").orElseThrow());

        assertEquals(withoutFlag(file, flag), MAPPER.readTree(directory.resolve(file).toFile()));
    }

    /** A journal that cannot be read is cut at the first such record, so what follows it would be lost for good. */
    @ParameterizedTest
    @MethodSource("files")
    <V> void aJournalThatHoldsTheFlagIsReplayedWhole(String file, Class<V> type, String flag) throws IOException {
        Path journal = directory.resolve("data.wal");
        WalStorage<String, JsonNode> before = new WalStorage<>(directory.resolve(file), journal,
                new TypeReference<Map<String, JsonNode>>() {}, Long.MAX_VALUE);
        before.load();
        before.put("stored", original(file).get("stored"));
        before.stopWorkers();

        WalStorage<String, V> after = new WalStorage<>(directory.resolve(file), journal, mapOf(type), Long.MAX_VALUE);
        after.load();
        try {
            assertEquals(withoutFlag(file, flag), tree(Map.of("stored", after.get("stored").orElseThrow())));
        } finally {
            after.shutdown();
        }
    }

    private <V> PersistentStorage<String, V> openWith(JsonNode contents, String file, Class<V> type) {
        MAPPER.writeValue(directory.resolve(file).toFile(), contents);
        PersistentStorage<String, V> store = new PersistentStorage<>(directory.resolve(file), mapOf(type));
        store.load();
        return store;
    }

    private static <V> TypeReference<Map<String, V>> mapOf(Class<V> type) {
        return new TypeReference<>() {
            @Override
            public Type getType() {
                return MAPPER.getTypeFactory().constructMapType(Map.class, String.class, type);
            }
        };
    }

    private static JsonNode withoutFlag(String file, String flag) throws IOException {
        JsonNode stored = original(file);
        JsonPointer pointer = JsonPointer.compile(flag);
        assertTrue(stored.at(pointer).isBoolean(), "the fixture holds the flag");
        ((ObjectNode) stored.at(pointer.head())).remove(pointer.last().getMatchingProperty());
        return stored;
    }

    private static JsonNode original(String file) throws IOException {
        try (InputStream original =
                     StoredDerivedFlagTest.class.getResourceAsStream("/storage/derived-flags/" + file)) {
            return MAPPER.readTree(original);
        }
    }

    private static JsonNode tree(Object value) {
        return MAPPER.readTree(MAPPER.writeValueAsString(value));
    }
}
