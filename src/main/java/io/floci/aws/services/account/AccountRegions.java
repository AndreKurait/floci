package io.floci.aws.services.account;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.account.model.AccountRegionTransition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.Map;

/**
 * The opt-in Regions each account enabled or disabled, which {@code DescribeRegions} of EC2 reads too.
 * {@link AccountRegionService} changes and clears them.
 */
@ApplicationScoped
public class AccountRegions {

    static final String ENABLED = "ENABLED";
    static final String DISABLED = "DISABLED";

    private final AccountAwareStorageBackend<AccountRegionTransition> transitions;
    private final Clock clock;

    @Inject
    public AccountRegions(StorageFactory storageFactory, Clock clock) {
        this.transitions = storageFactory.create("account", "account-region-transitions.json",
                new TypeReference<Map<String, AccountRegionTransition>>() {});
        this.clock = clock;
    }

    /** Whether the account can use the Region: one that needs no opt-in, or one it enabled. */
    public boolean isEnabled(String accountId, AwsPartition.Region region) {
        if (!region.optIn()) {
            return true;
        }
        String partition = AwsPartitions.forRegionOrCommercial(region.id()).id();
        return ENABLED.equals(status(region, transition(accountId, partition, region), clock.millis()));
    }

    AccountRegionTransition transition(String owner, String partition, AwsPartition.Region region) {
        AccountRegionTransition value = transitions.getForAccount(owner, key(partition, region.id())).orElse(null);
        if (value != null && (!region.optIn() || !owner.equals(value.accountId())
                || !partition.equals(value.partition()) || !region.id().equals(value.regionName())
                || !(ENABLED.equals(value.terminalStatus()) || DISABLED.equals(value.terminalStatus()))
                || value.deadlineMillis() < 0 || value.revision() == null || value.revision().isBlank())) {
            throw new AwsException("InternalServerException", "Stored Account Region identity is invalid.", 500);
        }
        return value;
    }

    static String status(AwsPartition.Region region, AccountRegionTransition transition, long now) {
        if (!region.optIn()) {
            return "ENABLED_BY_DEFAULT";
        }
        if (transition == null) {
            return DISABLED;
        }
        return now >= transition.deadlineMillis() ? transition.terminalStatus()
                : startedStatus(transition.terminalStatus());
    }

    /** The status a change to {@code terminalStatus} has until it completes. */
    static String startedStatus(String terminalStatus) {
        return ENABLED.equals(terminalStatus) ? "ENABLING" : "DISABLING";
    }

    void store(AccountRegionTransition next) {
        transitions.putAllAtomicallyForAccount(next.accountId(),
                Map.of(key(next.partition(), next.regionName()), next));
    }

    void clear() {
        transitions.clear();
    }

    private static String key(String partition, String region) {
        return partition + "/" + region;
    }
}
