package io.floci.aws.services.amazonmq;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amazonmq.model.ConfigurationState;
import io.floci.aws.services.amazonmq.model.ConfigurationState.Scope;
import io.floci.aws.services.amazonmq.model.MqConfiguration;
import io.floci.aws.services.amazonmq.model.MqConfiguration.Revision;
import io.floci.aws.services.amazonmq.model.MqEngine;
import io.floci.core.storage.StorageJson;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The stored configurations of Amazon MQ, one record for each by {@code region::id} in its owner's account.
 *
 * <p>Floci once kept every configuration of an account and Region in one {@link ConfigurationState}. The file still
 * has its name, so its records are read as JSON, and those in the old form are taken apart when the store is opened.
 */
final class AmazonMqConfigurationStore {

    static final String KEY_SEPARATOR = "::";

    private final AccountAwareStorageBackend<JsonNode> records;

    AmazonMqConfigurationStore(StorageFactory storageFactory) {
        this(storageFactory.create("amazonmq", "amazonmq-configurations.json",
                new TypeReference<Map<String, JsonNode>>() {}));
    }

    AmazonMqConfigurationStore(AccountAwareStorageBackend<JsonNode> records) {
        this.records = records;
        records.scanAllAccountEntries(key -> !key.contains(KEY_SEPARATOR)).forEach(this::takeApart);
    }

    static String key(String region, String id) {
        return region + KEY_SEPARATOR + id;
    }

    Optional<MqConfiguration> get(String key) {
        return records.get(key).map(AmazonMqConfigurationStore::read);
    }

    /** As {@link #get}, of the account named and without moving the record there. */
    Optional<MqConfiguration> readInAccount(String accountId, String key) {
        return AccountAwareStorageBackend.readInAccount(records, accountId, key).map(AmazonMqConfigurationStore::read);
    }

    List<MqConfiguration> scan(Predicate<String> keys) {
        return records.scan(keys).stream().map(AmazonMqConfigurationStore::read).toList();
    }

    /** Stores the configuration; one that cannot be written stays as it was, in memory too. */
    void put(String key, MqConfiguration configuration) {
        records.putAllAtomically(Map.of(key, write(configuration)));
    }

    /** Puts a record for each configuration in the place of {@code old}, all in one write. */
    private void takeApart(AccountEntry<JsonNode> old) {
        ConfigurationState state = StorageJson.mapper().treeToValue(old.value(), ConfigurationState.class);
        Scope scope = state.scope();
        Map<String, JsonNode> apart = new LinkedHashMap<>();
        state.configurations().forEach((id, configuration) ->
                apart.put(key(scope.region(), id), write(converted(configuration))));
        // What was kept of a deleted one is its ID, so that an update of it is still answered as one of a deleted one.
        state.retired().forEach((id, deleted) -> apart.put(key(scope.region(), id), write(new MqConfiguration(id,
                AmazonMqConfigurationService.arn(scope.partition(), scope.region(), scope.accountId(), id), null,
                MqEngine.RABBITMQ, null, null, deleted, Map.of(), List.of(), true))));
        records.applyAtomicallyForAccount(old.accountId(), apart, Set.of(old.key()));
    }

    private static MqConfiguration converted(ConfigurationState.Configuration old) {
        MqEngine engine = MqEngine.valueOf(old.engineType());
        List<Revision> revisions = new ArrayList<>();
        old.revisions().forEach(revision -> revisions.add(revision.data() == null
                ? AmazonMqConfigurationService.firstRevision(old.name(), engine, old.engineVersion(), revision.created())
                : new Revision(revision.revision(), revision.created(),
                        revision.description().isEmpty() ? null : revision.description(), revision.data())));
        return new MqConfiguration(old.id(), old.arn(), old.name(), engine, old.engineVersion(),
                old.authenticationStrategy().toLowerCase(Locale.ROOT), old.created(), old.tags(), revisions, false);
    }

    private static MqConfiguration read(JsonNode record) {
        return StorageJson.mapper().treeToValue(record, MqConfiguration.class);
    }

    private static JsonNode write(MqConfiguration configuration) {
        return StorageJson.mapper().valueToTree(configuration);
    }
}
