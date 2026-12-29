package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.function.Function;

/**
 * The insights, custom actions and automation rules Floci once stored in one file, each as the members the API gives it.
 * They move to the file of their kind when it is opened.
 */
final class EarlierSecurityHubResources {

    private static final String FILE = "securityhub-resources.json";

    private EarlierSecurityHubResources() {
    }

    /** Moves those whose ARN's resource starts with {@code kind} to {@code store}, which keeps what it has already. */
    static <T> void move(StorageFactory storageFactory, String kind, AccountAwareStorageBackend<T> store,
                         Function<ObjectNode, T> read) {
        AccountAwareStorageBackend<ObjectNode> earlier = storageFactory.create("securityhub", FILE,
                new TypeReference<Map<String, ObjectNode>>() {});
        for (AccountEntry<ObjectNode> entry : earlier.scanAllAccountEntries(
                arn -> AwsArnUtils.parse(arn).resource().startsWith(kind))) {
            if (store.getForAccount(entry.accountId(), entry.key()).isEmpty()) {
                store.putAllDurablyForAccount(entry.accountId(), Map.of(entry.key(), read.apply(entry.value())));
            }
            earlier.deleteForAccount(entry.accountId(), entry.key());
        }
    }
}
