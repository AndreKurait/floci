package io.floci.aws.core.common.docker;

import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The security groups of a workload in a VPC, as the request that runs it named them.
 *
 * @param accountId the account of the workload, whose groups they are, also in a VPC another account shares
 * @param ids       at least one group's id
 */
public record WorkloadGroups(String accountId, Set<String> ids) {

    private static final Pattern ID = Pattern.compile("sg-[0-9A-Za-z-]+");

    public WorkloadGroups {
        ids = Set.copyOf(ids);
    }

    /** The groups of {@code ids}, without what is no group's id; null when none is left, or no account is known. */
    public static WorkloadGroups of(String accountId, Collection<String> ids) {
        if (accountId == null || accountId.isBlank() || ids == null) {
            return null;
        }
        Set<String> groups = new TreeSet<>();
        ids.stream().filter(id -> id != null && ID.matcher(id).matches()).forEach(groups::add);
        return groups.isEmpty() ? null : new WorkloadGroups(accountId, groups);
    }
}
