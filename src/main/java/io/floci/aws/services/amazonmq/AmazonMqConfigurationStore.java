package io.floci.aws.services.amazonmq;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.StoredRecords;
import io.floci.aws.services.amazonmq.model.ConfigurationState;
import io.floci.aws.services.amazonmq.model.ConfigurationState.Scope;
import io.floci.aws.services.amazonmq.model.MqConfiguration;
import io.floci.aws.services.amazonmq.model.MqConfiguration.Revision;
import io.floci.aws.services.amazonmq.model.MqEngine;
import io.floci.core.storage.StorageJson;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The stored configurations of Amazon MQ, one record for each by {@code region::id} in its owner's account.
 *
 * <p>Floci once kept every configuration of an account and Region in one {@link ConfigurationState}. The file still
 * has its name, so its records are read as JSON, and those in the old form are taken apart when the store is opened.
 * One that can't be read stays as it is stored, and what asks for a configuration of its account and Region fails.
 */
final class AmazonMqConfigurationStore {

    static final String KEY_SEPARATOR = "::";

    private static final String FILE = "amazonmq-configurations.json";
    private static final Logger LOG = Logger.getLogger(AmazonMqConfigurationStore.class);
    private static final ObjectReader READER = StoredRecords.json(FILE, MqConfiguration.class);

    private final AccountAwareStorageBackend<JsonNode> records;
    /** The keys, {@code partition/region}, of the old records of any account that could not be read. */
    private final Set<String> unread = new HashSet<>();

    AmazonMqConfigurationStore(StorageFactory storageFactory) {
        this(storageFactory.create("amazonmq", FILE,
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
        requireRead(regionOf(key), records::get);
        return records.get(key).map(AmazonMqConfigurationStore::read);
    }

    /** As {@link #get}, of the account named and without moving the record there. */
    Optional<MqConfiguration> readInAccount(String accountId, String key) {
        requireRead(regionOf(key), old -> AccountAwareStorageBackend.readInAccount(records, accountId, old));
        return AccountAwareStorageBackend.readInAccount(records, accountId, key).map(AmazonMqConfigurationStore::read);
    }

    /** The configurations of the calling account in {@code region}. */
    List<MqConfiguration> list(String region) {
        requireRead(region, records::get);
        return scan(key -> key.startsWith(region + KEY_SEPARATOR));
    }

    /** The configurations of the calling account in every Region, but for those of a record that can't be read. */
    List<MqConfiguration> readable() {
        return scan(key -> key.contains(KEY_SEPARATOR));
    }

    private List<MqConfiguration> scan(Predicate<String> keys) {
        return records.scan(keys).stream().map(AmazonMqConfigurationStore::read).toList();
    }

    private static String regionOf(String key) {
        return key.substring(0, key.indexOf(KEY_SEPARATOR));
    }

    /** Fails where {@code lookup}, of one account, finds an old record of {@code region} that could not be read. */
    private void requireRead(String region, Function<String, Optional<JsonNode>> lookup) {
        for (String old : unread) {
            if (old.endsWith("/" + region) && lookup.apply(old).isPresent()) {
                throw new IllegalStateException("The Amazon MQ configurations stored under " + old
                        + " can't be read; Floci's log of its start says why");
            }
        }
    }

    /** Stores the configuration; one that cannot be written stays as it was, in memory too. */
    void put(String key, MqConfiguration configuration) {
        requireRead(regionOf(key), records::get);
        records.putAllAtomically(Map.of(key, write(configuration)));
    }

    /** Puts a record for each configuration in the place of {@code old}, all in one write. */
    private void takeApart(AccountEntry<JsonNode> old) {
        Map<String, JsonNode> apart;
        try {
            apart = apart(old.value());
        } catch (RuntimeException unreadable) {
            LOG.errorv(unreadable, "The Amazon MQ configurations of account {0} stored under {1} in "
                    + "amazonmq-configurations.json can''t be read. They stay there as they are, and requests for "
                    + "configurations of that account and Region fail", old.accountId(), old.key());
            unread.add(old.key());
            return;
        }
        records.applyAtomicallyForAccount(old.accountId(), apart, Set.of(old.key()));
    }

    private static Map<String, JsonNode> apart(JsonNode old) {
        ConfigurationState state = StorageJson.mapper().treeToValue(old, ConfigurationState.class);
        Scope scope = state.scope();
        Map<String, JsonNode> apart = new LinkedHashMap<>();
        state.configurations().forEach((id, configuration) ->
                apart.put(key(scope.region(), id), write(converted(configuration))));
        // What was kept of a deleted one is its ID, so that an update of it is still answered as one of a deleted one.
        state.retired().forEach((id, deleted) -> apart.put(key(scope.region(), id), write(new MqConfiguration(id,
                AmazonMqConfigurationService.arn(scope.partition(), scope.region(), scope.accountId(), id), null,
                MqEngine.RABBITMQ, null, null, deleted, Map.of(), List.of(), true))));
        return apart;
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
        return READER.readValue(record);
    }

    private static JsonNode write(MqConfiguration configuration) {
        return StorageJson.mapper().valueToTree(configuration);
    }
}
