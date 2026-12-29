package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CacheIdentifiers;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.memorydb.MemoryDbParameters.DefaultGroup;
import io.floci.aws.services.memorydb.MemoryDbParameters.Family;
import io.floci.aws.services.memorydb.MemoryDbParameters.Parameter;
import io.floci.aws.services.memorydb.model.ParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.memorydb.MemoryDbParameters.invalid;

/**
 * MemoryDB's parameter groups and subnet groups. Every change is made under this service's monitor, as is the read of
 * the clusters using a group that decides whether it can be deleted.
 *
 * <p>A subnet group says the VPC of its clusters. The {@code default} one, which a cluster that names none is in, is
 * the default VPC with its default subnets; it is only stored once a request changes or tags it, and follows the
 * default VPC when that is deleted and made again.
 */
@ApplicationScoped
public class MemoryDbGroupService implements Resettable {

    private static final Logger LOG = Logger.getLogger(MemoryDbGroupService.class);
    static final String PARAMETER_GROUP = "parametergroup";
    static final String SUBNET_GROUP = "subnetgroup";
    static final String DEFAULT_SUBNET_GROUP = "default";
    private static final String COMBINATION = "InvalidParameterCombinationException";
    private static final int MAX_NAME_LENGTH = 255;
    private static final int MAX_DESCRIPTION_LENGTH = 255;
    private static final int MAX_CHANGED_PARAMETERS = 20;
    private static final int MAX_GROUPS = 300;
    private static final int MAX_SUBNETS = 20;
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final int MAX_TAG_VALUE_LENGTH = 256;

    private final AccountAwareStorageBackend<ParameterGroup> parameterGroups;
    private final AccountAwareStorageBackend<SubnetGroup> subnetGroups;
    private final RegionResolver regionResolver;
    private final Ec2Service ec2Service;
    private final VpcResources vpcs;
    private boolean resetting;
    /** How many clusters being created or changed hold each group, by account, Region, type and name. */
    private final Map<String, Integer> held = new HashMap<>();

    @Inject
    public MemoryDbGroupService(StorageFactory storageFactory, RegionResolver regionResolver, Ec2Service ec2Service,
                                VpcResources vpcs) {
        this.parameterGroups = storageFactory.create("memorydb", "memorydb-parameter-groups.json",
                new TypeReference<Map<String, ParameterGroup>>() {});
        this.subnetGroups = storageFactory.create("memorydb", "memorydb-subnet-groups.json",
                new TypeReference<Map<String, SubnetGroup>>() {});
        this.regionResolver = regionResolver;
        this.ec2Service = ec2Service;
        this.vpcs = vpcs;
        parameterGroups.scanAllAccountEntries(MemoryDbGroupService::namesPartition).forEach(this::dropPartition);
    }

    /** Whether {@code key} is one an earlier Floci stored a parameter group under, with the partition first. */
    private static boolean namesPartition(String key) {
        return key.indexOf(':') != key.lastIndexOf(':');
    }

    private void dropPartition(AccountEntry<ParameterGroup> earlier) {
        String key = earlier.key().substring(earlier.key().indexOf(':') + 1);
        if (parameterGroups.getForAccount(earlier.accountId(), key).isEmpty()) {
            AccountAwareStorageBackend.moveInAccount(parameterGroups, earlier.accountId(), earlier.key(), key,
                    earlier.value());
        }
    }

    /** A reset waits for the change that goes on, and a group made after it would outlive the clearing of the stores. */
    @Override
    public synchronized void beforeReset() {
        resetting = true;
    }

    @Override
    public void clear() {
        // The storage factory clears the stores.
    }

    @Override
    public synchronized void afterReset() {
        resetting = false;
    }

    private void admit() {
        if (resetting) {
            throw new AwsException("ServiceUnavailable", "Floci's state is being reset. Try again.", 503);
        }
    }

    /** A parameter as a group has it: its value, or null for none, and whether a caller set it. */
    record ParameterValue(Parameter parameter, String value, boolean set, String minimumEngineVersion) {
    }

    /** The groups a cluster takes, kept from being deleted until it is stored. A group it takes none of is null. */
    final class Hold implements AutoCloseable {

        private final String parameterGroup;
        private final String subnetGroup;
        private final List<String> keys;

        private Hold(String region, String parameterGroup, String subnetGroup) {
            this.parameterGroup = parameterGroup;
            this.subnetGroup = subnetGroup;
            this.keys = Stream.of(
                    Optional.ofNullable(parameterGroup).map(name -> holdKey(region, PARAMETER_GROUP, name)),
                    Optional.ofNullable(subnetGroup).map(name -> holdKey(region, SUBNET_GROUP, name)))
                    .flatMap(Optional::stream).toList();
            keys.forEach(key -> held.merge(key, 1, Integer::sum));
        }

        String parameterGroup() {
            return parameterGroup;
        }

        String subnetGroup() {
            return subnetGroup;
        }

        @Override
        public void close() {
            synchronized (MemoryDbGroupService.this) {
                keys.forEach(key -> held.computeIfPresent(key, (ignored, count) -> count == 1 ? null : count - 1));
            }
        }
    }

    /**
     * Holds the groups a cluster of the engine version names, its parameter group being the family's default when it
     * names none.
     */
    synchronized Hold hold(String region, String engine, String engineVersion, String parameterGroup,
                           String subnetGroup) {
        Optional<String> family = MemoryDbParameters.familyOf(engine, engineVersion);
        String parameters = lower(parameterGroup);
        if (parameters == null) {
            parameters = family.flatMap(MemoryDbParameters::defaultGroupOf).orElse(null);
        } else {
            ParameterGroup named = findParameterGroup(parameters, region)
                    .orElseThrow(() -> parameterGroupNotFound(lower(parameterGroup)));
            if (family.isPresent() && !named.family().startsWith(family.get())) {
                throw new AwsException(COMBINATION, "Expected a parameter group of family " + family.get()
                        + " but found one of family " + named.family() + ".", 400);
            }
        }
        String subnets = lower(subnetGroup);
        if (subnets != null && findSubnetGroup(subnets, region).isEmpty()) {
            throw new AwsException(COMBINATION, "Subnet Group not found.", 400);
        }
        return new Hold(region, parameters, subnets);
    }

    synchronized ParameterGroup createParameterGroup(String name, String family, String description,
                                                     Map<String, String> tags, String region) {
        admit();
        String stored = requireIdentifier("ParameterGroupName", name);
        if (family == null || family.isBlank()) {
            throw invalid("Family is required.");
        }
        String storedFamily = lower(family);
        MemoryDbParameters.family(storedFamily);
        if (description != null && description.length() > MAX_DESCRIPTION_LENGTH) {
            throw invalid("Description is too long. Maximum length is " + MAX_DESCRIPTION_LENGTH);
        }
        if (parameterGroups.get(key(region, stored)).isPresent()) {
            throw new AwsException("ParameterGroupAlreadyExistsFault", "Parameter Group already exists.", 400);
        }
        if (customParameterGroups(region).size() >= MAX_GROUPS) {
            throw new AwsException("ParameterGroupQuotaExceededFault",
                    "You can have at most " + MAX_GROUPS + " parameter groups in a Region.", 400);
        }
        ParameterGroup group = new ParameterGroup(stored, storedFamily,
                description == null || description.isEmpty() ? " " : description,
                arn(region, PARAMETER_GROUP, stored), Map.of(), requireTagLengths(tags));
        parameterGroups.put(key(region, stored), group);
        LOG.infov("Created MemoryDB parameter group {0}", stored);
        return group;
    }

    /** The group of the name, or all without one. A blank is a name, as IAM has checked the request for that one. */
    public synchronized List<ParameterGroup> describeParameterGroups(String name, String region) {
        if (name == null || name.isEmpty()) {
            List<ParameterGroup> all = new ArrayList<>(customParameterGroups(region));
            MemoryDbParameters.defaultGroups().forEach(group -> all.add(builtIn(group, region)));
            return all;
        }
        return List.of(requireParameterGroup(name, region));
    }

    synchronized List<ParameterValue> describeParameters(String name, String region) {
        if (name == null || name.isBlank()) {
            throw invalid("ParameterGroupName is required.");
        }
        ParameterGroup group = requireParameterGroup(name, region);
        Family family = familyOf(group);
        return family.parameters().stream()
                .map(parameter -> new ParameterValue(parameter,
                        group.parameters().getOrDefault(parameter.name(), parameter.value()),
                        group.parameters().containsKey(parameter.name()), family.minimumEngineVersion()))
                .toList();
    }

    public synchronized ParameterGroup updateParameterGroup(String name, List<Map.Entry<String, String>> values,
                                                            String region) {
        admit();
        if (name == null || name.isBlank()) {
            throw invalid("ParameterGroupName is required.");
        }
        String stored = lower(name);
        if (MemoryDbParameters.defaultGroup(stored).isPresent()) {
            throw invalid("Cannot modify a default parameter group.");
        }
        ParameterGroup group = parameterGroups.get(key(region, stored))
                .orElseThrow(() -> parameterGroupNotFound(stored));
        if (values.isEmpty()) {
            throw invalid("ParameterNameValues is required.");
        }
        if (values.size() > MAX_CHANGED_PARAMETERS) {
            throw new AwsException(COMBINATION,
                    "Cannot modify more than " + MAX_CHANGED_PARAMETERS + " parameters in a single request", 400);
        }
        if (values.stream().map(Map.Entry::getKey).distinct().count() < values.size()) {
            throw invalid("Duplicate parameters specified in the same call");
        }
        Map<String, Parameter> known = parametersByName(group);
        Map<String, String> changed = new LinkedHashMap<>(group.parameters());
        for (Map.Entry<String, String> value : values) {
            Parameter parameter = known.get(value.getKey());
            if (parameter == null) {
                throw invalid("Could not find parameter with name: " + value.getKey());
            }
            if (value.getValue() == null) {
                throw invalid("ParameterValue is required for parameter " + value.getKey() + ".");
            }
            parameter.check(value.getValue());
            changed.put(value.getKey(), value.getValue());
        }
        return store(group.withParameters(changed), region);
    }

    /** Gives the named parameters, or all of them, their family's default values again. */
    public synchronized ParameterGroup resetParameterGroup(String name, boolean all, List<String> parameters,
                                                           String region) {
        admit();
        ParameterGroup group = requireCustomGroup(name, region);
        if (all && !parameters.isEmpty()) {
            throw new AwsException(COMBINATION,
                    "May not specify both ResetAllParameters and a list of parameters to reset.", 400);
        }
        if (!all && parameters.isEmpty()) {
            throw new AwsException(COMBINATION,
                    "Must specify either ResetAllParameters or a list of parameters to reset.", 400);
        }
        Map<String, Parameter> known = parametersByName(group);
        List<String> unknown = parameters.stream().filter(parameter -> !known.containsKey(parameter)).toList();
        if (!unknown.isEmpty()) {
            throw invalid("The following parameters are not defined for the specified group: "
                    + String.join(", ", unknown));
        }
        Map<String, String> changed = new LinkedHashMap<>(all ? Map.of() : group.parameters());
        parameters.forEach(changed::remove);
        return store(group.withParameters(changed), region);
    }

    /**
     * Puts the values back that a group had, for the rollback of a stack. They are not checked: an earlier Floci took
     * names and values that MemoryDB does not have.
     */
    public synchronized void restoreParameters(String name, Map<String, String> parameters, String region) {
        admit();
        store(requireCustomGroup(name, region).withParameters(parameters), region);
    }

    synchronized ParameterGroup deleteParameterGroup(String name, String region, Predicate<String> used) {
        admit();
        ParameterGroup group = requireCustomGroup(name, region);
        if (isUsed(region, PARAMETER_GROUP, group.name(), used)) {
            throw new AwsException("InvalidParameterGroupStateFault",
                    "Parameter group " + group.name() + " is used by a cluster.", 400);
        }
        parameterGroups.delete(key(region, group.name()));
        LOG.infov("Deleted MemoryDB parameter group {0}", group.name());
        return group;
    }

    synchronized SubnetGroup createSubnetGroup(String name, String description, List<String> subnetIds,
                                               Map<String, String> tags, String region) {
        admit();
        String stored = requireIdentifier("SubnetGroupName", name);
        if (subnetIds.isEmpty()) {
            throw invalid("SubnetIds is required.");
        }
        if (DEFAULT_SUBNET_GROUP.equals(stored) || subnetGroups.get(key(region, stored)).isPresent()) {
            throw new AwsException("SubnetGroupAlreadyExistsFault", "Subnet group " + stored + " already exists.", 400);
        }
        if (customSubnetGroups(region).size() >= MAX_GROUPS) {
            throw new AwsException("SubnetGroupQuotaExceededFault",
                    "You can have at most " + MAX_GROUPS + " subnet groups in a Region.", 400);
        }
        Placement placement = place(subnetIds, region);
        SubnetGroup group = new SubnetGroup(stored, description, placement.vpcId(), placement.subnets(),
                arn(region, SUBNET_GROUP, stored), tags);
        subnetGroups.put(key(region, stored), group);
        LOG.infov("Created MemoryDB subnet group {0} in {1}", stored, group.vpcId());
        return group;
    }

    /** As {@link #describeParameterGroups}. */
    public synchronized List<SubnetGroup> describeSubnetGroups(String name, String region) {
        if (name == null || name.isEmpty()) {
            List<SubnetGroup> all = new ArrayList<>(customSubnetGroups(region));
            findSubnetGroup(DEFAULT_SUBNET_GROUP, region).ifPresent(all::add);
            return all;
        }
        return List.of(requireSubnetGroup(name, region));
    }

    /** Replaces the description, the whole set of subnets, or both. An empty {@code subnetIds} keeps the subnets. */
    public synchronized SubnetGroup updateSubnetGroup(String name, String description, List<String> subnetIds,
                                                      String region) {
        admit();
        SubnetGroup group = requireSubnetGroup(name, region);
        if (description == null && subnetIds.isEmpty()) {
            throw invalid("No modifications were requested.");
        }
        Placement placement = subnetIds.isEmpty()
                ? new Placement(group.vpcId(), group.subnets()) : place(subnetIds, region);
        if (!Objects.equals(placement.vpcId(), group.vpcId())) {
            throw new AwsException("InvalidSubnet",
                    "The subnets are not in " + group.vpcId() + ", the VPC of the subnet group.", 400);
        }
        SubnetGroup updated = new SubnetGroup(group.name(), description == null ? group.description() : description,
                placement.vpcId(), placement.subnets(), group.arn(), group.tags());
        subnetGroups.put(key(region, group.name()), updated);
        return updated;
    }

    synchronized SubnetGroup deleteSubnetGroup(String name, String region, Predicate<String> used) {
        admit();
        SubnetGroup group = requireSubnetGroup(name, region);
        if (DEFAULT_SUBNET_GROUP.equals(group.name())) {
            throw invalid("The default subnet group cannot be deleted.");
        }
        if (isUsed(region, SUBNET_GROUP, group.name(), used)) {
            throw new AwsException("SubnetGroupInUseFault",
                    "Subnet group " + group.name() + " is used by a cluster.", 400);
        }
        subnetGroups.delete(key(region, group.name()));
        LOG.infov("Deleted MemoryDB subnet group {0}", group.name());
        return group;
    }

    /**
     * The tags of the group of the type and name, changed first by {@code change}; empty for a group not held. A
     * default parameter group has those an earlier Floci let be put on it.
     */
    synchronized Optional<Map<String, String>> tags(String type, String name, String region,
                                                    UnaryOperator<Map<String, String>> change) {
        String key = key(region, name);
        return SUBNET_GROUP.equals(type)
                ? tags(subnetGroups, key, findSubnetGroup(name, region), SubnetGroup::tags, SubnetGroup::withTags,
                        change)
                : tags(parameterGroups, key, parameterGroups.get(key).or(() -> findParameterGroup(name, region)),
                        ParameterGroup::tags, ParameterGroup::withTags,
                        tags -> requireTagLengths(change.apply(tags)));
    }

    /** The tags, which AWS limits to 128 characters of a key and 256 of a value; read for parameter groups alone. */
    private static Map<String, String> requireTagLengths(Map<String, String> tags) {
        tags.forEach((key, value) -> {
            if (key.isEmpty() || key.codePointCount(0, key.length()) > MAX_TAG_KEY_LENGTH) {
                throw invalid("Tag keys must have 1 to " + MAX_TAG_KEY_LENGTH + " characters.");
            }
            if (value.codePointCount(0, value.length()) > MAX_TAG_VALUE_LENGTH) {
                throw invalid("Tag values must have at most " + MAX_TAG_VALUE_LENGTH + " characters.");
            }
        });
        return tags;
    }

    private <T> Optional<Map<String, String>> tags(AccountAwareStorageBackend<T> store, String key, Optional<T> found,
                                                   Function<T, Map<String, String>> tags,
                                                   BiFunction<T, Map<String, String>, T> withTags,
                                                   UnaryOperator<Map<String, String>> change) {
        return found.map(group -> {
            T changed = withTags.apply(group, change.apply(new LinkedHashMap<>(tags.apply(group))));
            if (!changed.equals(group)) {
                admit();
                store.put(key, changed);
            }
            return new LinkedHashMap<>(tags.apply(changed));
        });
    }

    /**
     * The tags stored of the group of the type and name in {@code accountId}, read for IAM: without making the default
     * VPC, which a look for the default subnet group may.
     */
    synchronized Map<String, String> storedTags(String accountId, String type, String name, String region) {
        admit();
        String key = key(region, name);
        return SUBNET_GROUP.equals(type)
                ? subnetGroups.getForAccount(accountId, key).map(SubnetGroup::tags).orElse(Map.of())
                : parameterGroups.getForAccount(accountId, key).map(ParameterGroup::tags).orElse(Map.of());
    }

    /**
     * The tags of the parameter group {@code arn} names, read for IAM as {@link #storedTags} does; none when that is
     * not one of the partition, Region and account.
     */
    public Map<String, String> parameterGroupTags(String arn, String partition, String region, String accountId) {
        String prefix = MemoryDbParameterGroupTarget.arn(partition, region, accountId, "");
        return arn != null && arn.startsWith(prefix)
                ? storedTags(accountId, PARAMETER_GROUP, arn.substring(prefix.length()), region) : Map.of();
    }

    /**
     * Where {@code accountId}'s cluster {@code cluster} in the group {@code name} is. A group that is not there tells
     * no VPC, and neither does null, which a cluster stored before Floci recorded its group has: any VPC of the
     * account and Region may be that one's, so a workload in each of them is let in.
     */
    VpcResource vpcOf(String accountId, String region, String cluster, String name) {
        if (name == null) {
            return vpcs.inAnyVpcOf(accountId, region);
        }
        SubnetGroup group = subnetGroups.getForAccount(accountId, key(region, name))
                .filter(stored -> inItsVpc(stored, accountId, region)).orElse(null);
        if (group != null) {
            return vpcs.in(accountId, region, group.vpcId(),
                    group.subnets().stream().map(SubnetGroup.Member::identifier).toList());
        }
        return DEFAULT_SUBNET_GROUP.equals(name) ? vpcs.in(accountId, region, null, List.of())
                : vpcs.withoutItsSubnetGroup("MemoryDB cluster " + cluster + " of account " + accountId, name);
    }

    /** The network types a group's subnet supports now: the guide names {@code ipv4}, dual stack and {@code ipv6}. */
    Set<String> networkTypes(SubnetGroup.Member member, String region) {
        return ec2Service.subnetMetadata(region, List.of(member.identifier())).stream()
                .findFirst()
                .map(MemoryDbGroupService::networkTypes)
                .orElse(Set.of("ipv4"));
    }

    /** The types every one of a group's subnets supports, which a cluster placed across them can have. */
    static Set<String> sharedNetworkTypes(Collection<Set<String>> supported) {
        return supported.stream().reduce((shared, types) -> {
            Set<String> both = new LinkedHashSet<>(shared);
            both.retainAll(types);
            return both;
        }).orElse(Set.of());
    }

    private static Set<String> networkTypes(Subnet subnet) {
        boolean ipv6 = subnet.getIpv6CidrBlockAssociationSet() != null
                && !subnet.getIpv6CidrBlockAssociationSet().isEmpty();
        if (subnet.getCidrBlock() == null || subnet.getCidrBlock().isBlank()) {
            return Set.of("ipv6");
        }
        Set<String> types = new LinkedHashSet<>(List.of("ipv4"));
        if (ipv6) {
            types.add("dual_stack");
        }
        return types;
    }

    private record Placement(String vpcId, List<SubnetGroup.Member> subnets) {
    }

    /** The subnets of the ids, each once and in the order given, which must be in one VPC. */
    private Placement place(List<String> subnetIds, String region) {
        List<String> ids = subnetIds.stream().distinct().toList();
        if (ids.size() > MAX_SUBNETS) {
            throw new AwsException("SubnetQuotaExceededFault",
                    "A subnet group can have at most " + MAX_SUBNETS + " subnets.", 400);
        }
        Map<String, Subnet> found = ec2Service.describeSubnets(region, ids, Map.of()).stream()
                .collect(Collectors.toMap(Subnet::getSubnetId, subnet -> subnet));
        List<String> missing = ids.stream().filter(id -> !found.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw invalid("The provided input subnet ids are invalid : [" + String.join(", ", missing) + "].");
        }
        Set<String> vpcs = new HashSet<>();
        found.values().forEach(subnet -> vpcs.add(subnet.getVpcId()));
        if (vpcs.size() > 1) {
            throw new AwsException("InvalidSubnet", "The subnets of a subnet group must be in the same VPC.", 400);
        }
        // The guide adds IPv6-only subnets to groups for IPv6 alone.
        if (sharedNetworkTypes(found.values().stream().map(MemoryDbGroupService::networkTypes).toList()).isEmpty()) {
            throw new AwsException("SubnetNotAllowedFault",
                    "The subnets of a subnet group must support a common network type.", 400);
        }
        return new Placement(vpcs.iterator().next(), ids.stream()
                .map(id -> new SubnetGroup.Member(id, found.get(id).getAvailabilityZone())).toList());
    }

    private boolean isUsed(String region, String type, String name, Predicate<String> used) {
        return held.containsKey(holdKey(region, type, name)) || used.test(name);
    }

    private ParameterGroup store(ParameterGroup group, String region) {
        parameterGroups.put(key(region, group.name()), group);
        return group;
    }

    /** The caller's group of the name, which cannot be a default one: such a name is no valid identifier. */
    private ParameterGroup requireCustomGroup(String name, String region) {
        String stored = requireIdentifier("ParameterGroupName", name);
        return requireParameterGroup(stored, region);
    }

    private ParameterGroup requireParameterGroup(String name, String region) {
        if (name.length() > MAX_NAME_LENGTH) {
            throw tooLong("ParameterGroupName");
        }
        return findParameterGroup(lower(name), region).orElseThrow(() ->
                new AwsException("ParameterGroupNotFoundFault", "Parameter Group not found.", 400));
    }

    private Optional<ParameterGroup> findParameterGroup(String name, String region) {
        return MemoryDbParameters.defaultGroup(name).map(group -> builtIn(group, region))
                .or(() -> parameterGroups.get(key(region, name)));
    }

    /** Those callers made. A default group an earlier Floci took tags for is stored too, with nothing but the tags. */
    private List<ParameterGroup> customParameterGroups(String region) {
        return parameterGroups.scan(key -> key.startsWith(region + ":")).stream()
                .filter(group -> MemoryDbParameters.defaultGroup(group.name()).isEmpty()).toList();
    }

    private List<SubnetGroup> customSubnetGroups(String region) {
        return subnetGroups.scan(key -> key.startsWith(region + ":") && !key.equals(key(region, DEFAULT_SUBNET_GROUP)));
    }

    private SubnetGroup requireSubnetGroup(String name, String region) {
        if (name == null || name.isEmpty()) {
            throw invalid("SubnetGroupName is required.");
        }
        return findSubnetGroup(lower(name), region).orElseThrow(() ->
                new AwsException("SubnetGroupNotFoundFault", "Subnet group " + lower(name) + " not found.", 400));
    }

    private Optional<SubnetGroup> findSubnetGroup(String name, String region) {
        Optional<SubnetGroup> stored = subnetGroups.get(key(region, name));
        return stored.filter(group -> inItsVpc(group, regionResolver.getAccountId(), region))
                .or(() -> DEFAULT_SUBNET_GROUP.equals(name) ? defaultSubnetGroup(region, stored) : Optional.empty());
    }

    /** Whether {@code stored} still tells its VPC, as a default group does not once the default VPC is made again. */
    private boolean inItsVpc(SubnetGroup stored, String accountId, String region) {
        return !DEFAULT_SUBNET_GROUP.equals(stored.name())
                || ec2Service.defaultVpcIdOf(accountId, region).equals(stored.vpcId());
    }

    /**
     * The default VPC with its default subnets, described and tagged as {@code stored} for an earlier default VPC is;
     * empty for a Region whose default VPC or those are deleted.
     */
    private Optional<SubnetGroup> defaultSubnetGroup(String region, Optional<SubnetGroup> stored) {
        List<Subnet> subnets = ec2Service.describeSubnets(region, List.of(),
                Map.of("default-for-az", List.of("true")));
        if (subnets.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new SubnetGroup(DEFAULT_SUBNET_GROUP, stored.map(SubnetGroup::description).orElse(null),
                subnets.getFirst().getVpcId(), subnets.stream().sorted(Comparator.comparing(Subnet::getSubnetId))
                .map(subnet -> new SubnetGroup.Member(subnet.getSubnetId(), subnet.getAvailabilityZone())).toList(),
                arn(region, SUBNET_GROUP, DEFAULT_SUBNET_GROUP), stored.map(SubnetGroup::tags).orElse(Map.of())));
    }

    private ParameterGroup builtIn(DefaultGroup group, String region) {
        return new ParameterGroup(group.name(), group.family(), group.description(),
                arn(region, PARAMETER_GROUP, group.name()), group.values(), Map.of());
    }

    private static Family familyOf(ParameterGroup group) {
        return MemoryDbParameters.family(MemoryDbParameters.defaultGroup(group.name())
                .map(DefaultGroup::parametersOf).orElse(group.family()));
    }

    private static Map<String, Parameter> parametersByName(ParameterGroup group) {
        return familyOf(group).parameters().stream()
                .collect(Collectors.toMap(Parameter::name, parameter -> parameter));
    }

    private static String requireIdentifier(String member, String name) {
        if (name == null || name.isBlank()) {
            throw invalid(member + " is required.");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw tooLong(member);
        }
        if (!CacheIdentifiers.isValid(name)) {
            throw invalid(CacheIdentifiers.refusal(member));
        }
        return lower(name);
    }

    private static AwsException tooLong(String member) {
        return invalid("The parameter " + member + " is not a valid identifier because it is longer than "
                + MAX_NAME_LENGTH + " characters.");
    }

    private static AwsException parameterGroupNotFound(String name) {
        return new AwsException("ParameterGroupNotFoundFault", "ParameterGroup not found: " + name, 400);
    }

    private static String lower(String name) {
        return name == null ? null : name.toLowerCase(Locale.ROOT);
    }

    private String arn(String region, String type, String name) {
        return regionResolver.buildArn("memorydb", region, type + "/" + name);
    }

    private String holdKey(String region, String type, String name) {
        return regionResolver.getAccountId() + "/" + region + "/" + type + "/" + name;
    }

    private static String key(String region, String name) {
        return region + ":" + name;
    }
}
