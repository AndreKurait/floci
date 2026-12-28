package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Ec2PlacementGroup;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Tag;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Native placement groups, with the rules for the instances a launch or ModifyInstancePlacement puts into one. Which
 * instances those are is recorded on the instances. A group's record holds its tags, which IAM and Describe read, and
 * EC2's tag store has them too, as CreateTags, DeleteTags and DescribeTags know every resource's.
 */
@ApplicationScoped
public class Ec2PlacementGroupService implements Ec2TaggableResourceProvider {

    private static final Set<String> FILTERS = Set.of(
            "group-name", "group-id", "group-arn", "strategy", "state", "spread-level", "tag-key");

    private final AccountAwareStorageBackend<Ec2PlacementGroup> groups;
    private final RegionResolver regionResolver;
    private final Ec2PlacementGroupRequest request;
    private final Object registry = new Object();
    // How many launches and changes are putting an instance into a group now, by the group's generation.
    private final Map<String, Integer> holds = new HashMap<>();
    // Null on the hand-built ones of tests, which have no instances.
    @Inject
    Instance<Ec2Service> ec2;

    @Inject
    public Ec2PlacementGroupService(StorageFactory factory, RegionResolver regionResolver,
                                    Ec2PlacementGroupRequest request) {
        this(factory.create("ec2", "ec2-placement-groups.json",
                new TypeReference<Map<String, Ec2PlacementGroup>>() {}), regionResolver, request);
    }

    Ec2PlacementGroupService(AccountAwareStorageBackend<Ec2PlacementGroup> groups,
                             RegionResolver regionResolver, Ec2PlacementGroupRequest request) {
        this.groups = groups;
        this.regionResolver = regionResolver;
        this.request = request;
    }

    /** A group stored before EC2's tag store had its tags holds them alone. */
    void onStart(@Observes StartupEvent ignored) {
        groups.scanAllAccounts().stream().filter(group -> group.groupId() != null).forEach(this::storeTags);
    }

    private void storeTags(Ec2PlacementGroup group) {
        if (!group.tags().isEmpty() && ec2 != null && ec2.isResolvable()) {
            ec2.get().adoptTags(group.accountId(), group.region(), group.groupId(), group.tags().entrySet().stream()
                    .map(tag -> new Tag(tag.getKey(), tag.getValue())).toList());
        }
    }

    public record Scope(String accountId, String region, String partition) {
    }

    Scope scope(String region) {
        return new Scope(regionResolver.getAccountId(), region, regionResolver.partitionForRegion(region));
    }

    public Ec2PlacementGroup create(String region, String name, String strategy, Integer partitionCount,
                                    String spreadLevel, Map<String, String> tags, boolean dryRun) {
        Scope scope = scope(region);
        validateName(name);
        if ("spread".equals(strategy) && spreadLevel == null) {
            spreadLevel = "rack";
        }
        validateStrategy(strategy, partitionCount, spreadLevel);
        Map<String, String> copiedTags = Map.copyOf(tags);
        List<Tag> suppliedTags = copiedTags.entrySet().stream()
                .map(tag -> new Tag(tag.getKey(), tag.getValue())).toList();
        Ec2Service.validateNewResourceTags(suppliedTags);
        if (copiedTags.keySet().stream().anyMatch(key -> Ec2Service.isAwsTagKey(key) && !SystemTags.given(key))) {
            throw new AwsException("InvalidParameterValue", "Tag keys starting with 'aws:' are reserved.", 400);
        }
        synchronized (registry) {
            if (groups.getForAccount(scope.accountId(), key(scope, name)).isPresent()) {
                throw new AwsException("InvalidPlacementGroup.Duplicate",
                        "The placement group '" + name + "' already exists.", 400);
            }
            checkDryRun(dryRun);
            String id;
            List<Ec2PlacementGroup> current = ownedGroups(scope);
            do {
                id = "pg-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
            } while (containsId(current, id));
            Ec2PlacementGroup group = new Ec2PlacementGroup(scope.accountId(), scope.region(), scope.partition(),
                    name, id, UUID.randomUUID().toString(), strategy, partitionCount, spreadLevel, copiedTags);
            groups.putAllAtomicallyForAccount(scope.accountId(), Map.of(key(scope, name), group));
            storeTags(group);
            return group;
        }
    }

    public List<Ec2PlacementGroup> describe(String region, List<String> names, List<String> ids,
                                           List<Map.Entry<String, List<String>>> filters, boolean dryRun) {
        Scope scope = scope(region);
        if (!names.isEmpty() && !ids.isEmpty()) {
            throw new AwsException("UnsupportedOperation",
                    "Use GroupName or GroupId selectors separately for placement groups.", 400);
        }
        for (Map.Entry<String, List<String>> filter : filters) {
            if (!FILTERS.contains(filter.getKey()) && !filter.getKey().startsWith("tag:")) {
                throw new AwsException("InvalidParameterValue",
                        "The filter '" + filter.getKey() + "' is not supported for placement groups.", 400);
            }
            if (filter.getValue().isEmpty()) {
                throw new AwsException("InvalidParameterValue", "Each placement-group filter requires a value.", 400);
            }
        }
        synchronized (registry) {
            List<Ec2PlacementGroup> current = ownedGroups(scope);
            for (String name : names) {
                if (current.stream().noneMatch(group -> group.groupName().equals(name))) {
                    throw missing(name);
                }
            }
            for (String id : ids) {
                if (!containsId(current, id)) {
                    throw missing(id);
                }
            }
            List<Ec2PlacementGroup> result = current.stream()
                    .filter(group -> names.isEmpty() || names.contains(group.groupName()))
                    .filter(group -> ids.isEmpty() || ids.contains(group.groupId()))
                    .filter(group -> filters.stream().allMatch(filter -> matches(group, filter)))
                    .sorted(Comparator.comparing(Ec2PlacementGroup::groupName)).toList();
            checkDryRun(dryRun);
            return result;
        }
    }

    /** A group an instance is put into, which is not deleted until this is closed. */
    public final class Hold implements AutoCloseable {
        private final Ec2PlacementGroup group;

        private Hold(Ec2PlacementGroup group) {
            this.group = group;
        }

        Ec2PlacementGroup group() {
            return group;
        }

        @Override
        public void close() {
            synchronized (registry) {
                holds.computeIfPresent(group.generation(), (generation, count) -> count == 1 ? null : count - 1);
            }
        }
    }

    /**
     * The group {@code placement} names, held until the instance it is asked for is in it; null where it names none.
     * Refused where an instance of {@code tenancy} may not be in the group, or the partition is none of its.
     */
    Hold hold(String region, InstancePlacementRequest placement, String tenancy) {
        if (!placement.namesGroup()) {
            return null;
        }
        Scope scope = scope(region);
        synchronized (registry) {
            Ec2PlacementGroup group = named(scope, placement);
            requireTenancy(group, tenancy);
            requirePartition(group, placement.partitionNumber());
            holds.merge(group.generation(), 1, Integer::sum);
            return new Hold(group);
        }
    }

    private Ec2PlacementGroup named(Scope scope, InstancePlacementRequest placement) {
        String id = placement.groupId();
        if (id == null || id.isBlank()) {
            Ec2PlacementGroup group = find(scope, placement.groupName());
            if (group == null) {
                throw missing(placement.groupName());
            }
            return group;
        }
        if (placement.groupName() != null && !placement.groupName().isEmpty()) {
            throw new AwsException("InvalidParameterCombination",
                    "You can specify GroupId or GroupName, but not both.", 400);
        }
        if (!id.startsWith("pg-")) {
            throw new AwsException("InvalidPlacementGroupId.Malformed",
                    "Invalid id: \"" + id + "\" (expecting \"pg-...\")", 400);
        }
        return ownedGroups(scope).stream().filter(group -> group.groupId().equals(id)).findFirst()
                .orElseThrow(() -> missing(id));
    }

    /** Refuses a tenancy that an instance placed so may not have in the group it stays in. */
    void requireTenancy(String region, Placement placed, String tenancy) {
        Optional<Ec2PlacementGroup> group = placed.getGroupId() != null ? heldById(region, placed.getGroupId())
                : held(region, placed.getGroupName());
        group.ifPresent(held -> requireTenancy(held, tenancy));
    }

    private static void requireTenancy(Ec2PlacementGroup group, String tenancy) {
        String rule = switch (tenancy) {
            case "host" -> "Dedicated Hosts can't be launched in placement groups.";
            case "dedicated" -> {
                if ("spread".equals(group.strategy())) {
                    yield "Spread placement groups are not supported for Dedicated Instances.";
                }
                yield group.partitionCount() == null || group.partitionCount() <= 2 ? null
                        : "A partition placement group with Dedicated Instances can have a maximum of two partitions.";
            }
            default -> null;
        };
        if (rule != null) {
            throw new AwsException("InvalidParameterCombination", rule, 400);
        }
    }

    private static void requirePartition(Ec2PlacementGroup group, Integer partition) {
        if (partition == null) {
            return;
        }
        if (group.partitionCount() == null) {
            throw new AwsException("InvalidParameterCombination",
                    "PartitionNumber can only be given with a partition placement group.", 400);
        }
        if (partition < 1 || partition > group.partitionCount()) {
            throw new AwsException("InvalidParameterValue", "Value '" + partition + "' is not a valid value for"
                    + " PartitionNumber. Use a value between 1 and " + group.partitionCount() + ".", 400);
        }
    }

    /** Whether a cluster placement group takes no instances of the type: "burstable performance", Mac1 and M7i-flex. */
    static boolean excludesFromClusters(String instanceType) {
        return Ec2InstanceTypeCatalog.isBurstablePerformanceType(instanceType)
                || instanceType.startsWith("mac1.") || instanceType.startsWith("m7i-flex.");
    }

    /** The caller's group of that name, read in place. */
    public Optional<Ec2PlacementGroup> held(String region, String name) {
        Scope scope = scope(region);
        synchronized (registry) {
            return Optional.ofNullable(find(scope, name));
        }
    }

    /** The caller's group of that id, read in place. */
    public Optional<Ec2PlacementGroup> heldById(String region, String id) {
        Scope scope = scope(region);
        synchronized (registry) {
            return ownedGroups(scope).stream().filter(group -> group.groupId().equals(id)).findFirst();
        }
    }

    @Override
    public String resourceIdPrefix() {
        return "pg";
    }

    @Override
    public void requireResource(String region, String resourceId) {
        if (heldById(region, resourceId).isEmpty()) {
            throw missing(resourceId);
        }
    }

    @Override
    public void tagged(String region, String resourceId, List<Tag> tags) {
        Scope scope = scope(region);
        Map<String, String> held = new HashMap<>();
        tags.forEach(tag -> held.put(tag.getKey(), tag.getValue() == null ? "" : tag.getValue()));
        synchronized (registry) {
            Optional<Ec2PlacementGroup> group = heldById(region, resourceId);
            if (group.isEmpty()) {
                // Deleted while the request tagged it, so the tags just stored go with it.
                dropTags(scope, resourceId);
                return;
            }
            groups.putAllAtomicallyForAccount(scope.accountId(),
                    Map.of(key(scope, group.get().groupName()), group.get().withTags(held)));
        }
    }

    private void dropTags(Scope scope, String groupId) {
        if (ec2 != null && ec2.isResolvable()) {
            ec2.get().removeTags(scope.accountId(), scope.region(), groupId);
        }
    }

    /** Reads without migration or writes, and preserves absence against a later creation of the same name. */
    public Ec2PlacementGroup authorizationTarget(String region, String name) {
        Scope scope = scope(region);
        synchronized (registry) {
            Ec2PlacementGroup group = find(scope, name);
            Ec2PlacementGroupRequest.DeleteTarget target = request.capture(scope, name, group);
            if (!scope.equals(target.scope()) || !Objects.equals(name, target.name())) {
                throw missing(name);
            }
            return target.group();
        }
    }

    public void delete(String region, String name, boolean dryRun) {
        Scope scope = scope(region);
        validateName(name);
        synchronized (registry) {
            Ec2PlacementGroup current = find(scope, name);
            Ec2PlacementGroupRequest.DeleteTarget target = request.deleteTarget();
            if (target != null && (!scope.equals(target.scope()) || !name.equals(target.name())
                    || !Objects.equals(generation(current), generation(target.group())))) {
                throw missing(name);
            }
            if (current == null) {
                throw missing(name);
            }
            if (target != null && !current.tags().equals(target.group().tags())) {
                throw new AwsException("ConcurrentTagAccess",
                        "The tags of placement group '" + name + "' changed during the request. Please retry.", 400);
            }
            if (holds.containsKey(current.generation())
                    || ec2 != null && ec2.isResolvable() && ec2.get().hasInstanceIn(region, current)) {
                throw new AwsException("InvalidPlacementGroup.InUse",
                        "The placement group '" + name + "' is in use and may not be deleted.", 400);
            }
            checkDryRun(dryRun);
            groups.deleteAllAtomicallyForAccounts(Map.of(scope.accountId(), Set.of(key(scope, name))));
            dropTags(scope, current.groupId());
        }
    }

    private Ec2PlacementGroup find(Scope scope, String name) {
        if (name == null) {
            return null;
        }
        return groups.getForAccount(scope.accountId(), key(scope, name))
                .filter(group -> owned(scope, group) && name.equals(group.groupName())).orElse(null);
    }

    private List<Ec2PlacementGroup> ownedGroups(Scope scope) {
        return groups.scanForAccount(scope.accountId(), key -> key.startsWith(scope.region() + "::"))
                .stream().filter(group -> owned(scope, group)).toList();
    }

    private static boolean owned(Scope scope, Ec2PlacementGroup group) {
        return scope.accountId().equals(group.accountId()) && scope.region().equals(group.region())
                && scope.partition().equals(group.partition()) && group.groupName() != null
                && group.groupId() != null && group.generation() != null;
    }

    private static String key(Scope scope, String name) {
        return scope.region() + "::" + name;
    }

    private static String generation(Ec2PlacementGroup group) {
        return group == null ? null : group.generation();
    }

    private static boolean containsId(List<Ec2PlacementGroup> groups, String id) {
        return groups.stream().anyMatch(group -> group.groupId().equals(id));
    }

    private static boolean matches(Ec2PlacementGroup group, Map.Entry<String, List<String>> filter) {
        String name = filter.getKey();
        List<String> values = filter.getValue();
        if ("tag-key".equals(name)) {
            return group.tags().keySet().stream().anyMatch(key -> Ec2Service.matchesFilterValue(values, key));
        }
        String value = switch (name) {
            case "group-name" -> group.groupName();
            case "group-id" -> group.groupId();
            case "group-arn" -> group.arn();
            case "strategy" -> group.strategy();
            case "state" -> "available";
            case "spread-level" -> group.spreadLevel();
            default -> group.tags().get(name.substring("tag:".length()));
        };
        return value != null && Ec2Service.matchesFilterValue(values, value);
    }

    private static void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("MissingParameter", "GroupName is required.", 400);
        }
        if (name.length() > 255 || name.chars().anyMatch(character -> character > 127)) {
            throw new AwsException("InvalidParameterValue",
                    "GroupName must contain at most 255 ASCII characters.", 400);
        }
    }

    private static void validateStrategy(String strategy, Integer partitionCount, String spreadLevel) {
        if (strategy == null || strategy.isBlank()) {
            throw new AwsException("MissingParameter", "Strategy is required.", 400);
        }
        if ("precision-time".equals(strategy)) {
            throw new AwsException("UnsupportedOperation", "This placement strategy is not supported.", 400);
        }
        if (!Set.of("cluster", "partition", "spread").contains(strategy)) {
            throw new AwsException("InvalidParameterValue", "The placement strategy is invalid.", 400);
        }
        if ("partition".equals(strategy)) {
            if (partitionCount == null || partitionCount < 1 || partitionCount > 7 || spreadLevel != null) {
                throw new AwsException("InvalidParameterValue",
                        "Partition placement requires an explicit PartitionCount from 1 to 7 and no SpreadLevel.", 400);
            }
        } else if (partitionCount != null) {
            throw new AwsException("InvalidParameterCombination", "PartitionCount requires partition strategy.", 400);
        }
        if ("spread".equals(strategy)) {
            if ("host".equals(spreadLevel)) {
                throw new AwsException("UnsupportedOperation",
                        "Spread placement across hosts is only for Outposts, which are not supported.", 400);
            }
            if (!"rack".equals(spreadLevel)) {
                throw new AwsException("InvalidParameterValue", "The placement strategy is invalid.", 400);
            }
        } else if (spreadLevel != null) {
            throw new AwsException("InvalidParameterCombination", "SpreadLevel requires spread strategy.", 400);
        }
    }

    private static void checkDryRun(boolean dryRun) {
        if (dryRun) {
            throw new AwsException("DryRunOperation", "Request would have succeeded, but DryRun flag is set.", 412);
        }
    }

    private static AwsException missing(String name) {
        return new AwsException("InvalidPlacementGroup.Unknown",
                "The Placement Group '" + name + "' is unknown.", 400);
    }
}
