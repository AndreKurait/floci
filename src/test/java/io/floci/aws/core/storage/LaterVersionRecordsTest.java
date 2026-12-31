package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3ForkCommit;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3IntegrationConnection;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import io.floci.aws.services.amplifygen3.model.Gen3SourceUpload;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.StreamResourcePolicy;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.ecr.model.RegistrySettings;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.iam.model.VirtualMfaDevice;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.core.storage.StorageFormatScenarios.ACCOUNT;
import static io.floci.aws.core.storage.StorageFormatScenarios.INTERVAL_MS;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Records whose policy or code state grows by a member are still read by a version that doesn't know the
 * member: a store file that cannot be read keeps Floci from starting, so going back to an earlier image
 * works only when the record's class reads past it.
 */
class LaterVersionRecordsTest {

    private static final String SNAPSHOT_KEY = ACCOUNT + "/in-the-snapshot";
    private static final String LOG_KEY = ACCOUNT + "/in-the-log";

    @TempDir
    Path temp;

    static Stream<Arguments> records() {
        return Stream.of(
                Arguments.of("queueName", new TypeReference<Map<String, Queue>>() {}),
                Arguments.of("TopicArn", new TypeReference<Map<String, Topic>>() {}),
                Arguments.of("keyId", new TypeReference<Map<String, KmsKey>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Secret>>() {}),
                Arguments.of("functionName", new TypeReference<Map<String, LambdaFunction>>() {}),
                Arguments.of("serialNumber", new TypeReference<Map<String, VirtualMfaDevice>>() {}),
                Arguments.of("tableName", new TypeReference<Map<String, TableDefinition>>() {}),
                Arguments.of("policy", new TypeReference<Map<String, StreamResourcePolicy>>() {}),
                Arguments.of("itemKey", new TypeReference<Map<String, PointInTimeChange>>() {}),
                Arguments.of("repositoryName", new TypeReference<Map<String, Repository>>() {}),
                Arguments.of("policyText", new TypeReference<Map<String, RegistrySettings>>() {}),
                Arguments.of("appName", new TypeReference<Map<String, Gen3AccessControl>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Gen3Alias>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Gen3App>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Gen3Branch>>() {}),
                Arguments.of("id", new TypeReference<Map<String, Gen3Deployment>>() {}),
                Arguments.of("domainName", new TypeReference<Map<String, Gen3Domain>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Gen3Environment>>() {}),
                Arguments.of("appName", new TypeReference<Map<String, Gen3ForkCommit>>() {}),
                Arguments.of("owner", new TypeReference<Map<String, Gen3GitConnection>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Gen3IdentityProvider>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Gen3Integration>>() {}),
                Arguments.of("id", new TypeReference<Map<String, Gen3IntegrationConnection>>() {}),
                Arguments.of("name", new TypeReference<Map<String, Gen3NetworkConnector>>() {}),
                Arguments.of("id", new TypeReference<Map<String, Gen3SourceUpload>>() {}));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("records")
    <T> void aRecordWithAMemberOfALaterVersionIsRead(String member, TypeReference<Map<String, T>> type) {
        Path snapshot = temp.resolve("written.json");
        Path log = temp.resolve("written.wal");
        Path copiedSnapshot = temp.resolve("read/store.json");
        Path copiedLog = temp.resolve("read/store.wal");
        WalStorage<String, JsonNode> written = new WalStorage<>(snapshot, log, new TypeReference<>() {},
                INTERVAL_MS, WalDialect.AWS_CBOR);
        try {
            written.load();
            written.put(SNAPSHOT_KEY, laterRecord(member, "first"));
            written.flush();
            written.put(LOG_KEY, laterRecord(member, "second"));
            StorageFormatScenarios.copy(snapshot, copiedSnapshot);
            StorageFormatScenarios.copy(log, copiedLog);
        } finally {
            written.shutdown();
        }

        WalStorage<String, T> read = new WalStorage<>(copiedSnapshot, copiedLog, type, INTERVAL_MS,
                WalDialect.AWS_CBOR);
        try {
            read.load();
            assertEquals("first", memberOf(read, SNAPSHOT_KEY, member));
            assertEquals("second", memberOf(read, LOG_KEY, member));
        } finally {
            read.shutdown();
        }
    }

    private static ObjectNode laterRecord(String member, String value) {
        ObjectNode record = JsonNodeFactory.instance.objectNode();
        record.put(member, value);
        record.putObject("memberOfALaterVersion").putArray("values").add("a");
        return record;
    }

    private static <T> String memberOf(WalStorage<String, T> store, String key, String member) {
        return JacksonConfig.jsonMapper().valueToTree(store.get(key).orElseThrow()).path(member).asString();
    }
}
