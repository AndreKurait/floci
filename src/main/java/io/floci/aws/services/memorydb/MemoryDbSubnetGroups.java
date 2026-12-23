package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * MemoryDB's subnet groups, which say the VPC a cluster is in. The {@code default} one, which a cluster that names
 * none is in, is the default VPC with its default subnets; it is only stored once a request changes or tags it, and
 * follows the default VPC when that is deleted and made again.
 */
@ApplicationScoped
public class MemoryDbSubnetGroups {

    static final String DEFAULT = "default";

    private static final Logger LOG = Logger.getLogger(MemoryDbSubnetGroups.class);
    private static final Pattern NAME = Pattern.compile("(?!.*--)[a-zA-Z][a-zA-Z0-9-]{0,254}(?<!-)");

    private final AccountAwareStorageBackend<SubnetGroup> groups;
    private final RegionResolver regionResolver;
    private final Ec2Service ec2;
    private final VpcResources vpcs;

    @Inject
    public MemoryDbSubnetGroups(StorageFactory storageFactory, RegionResolver regionResolver, Ec2Service ec2,
                                VpcResources vpcs) {
        this.groups = storageFactory.create("memorydb", "memorydb-subnet-groups.json",
                new TypeReference<Map<String, SubnetGroup>>() {});
        this.regionResolver = regionResolver;
        this.ec2 = ec2;
        this.vpcs = vpcs;
        // Subnet groups saved before accounts sit under bare keys and go to the account their ARN names.
        AccountAwareStorageBackend.registerLegacyOwner(groups,
                group -> AwsArnUtils.accountOrDefault(group.getArn(), null));
    }

    /** The name {@code requested} is stored under, and named by in ARNs. */
    static String stored(String requested) {
        return requested.toLowerCase(Locale.ROOT);
    }

    public synchronized SubnetGroup create(String requested, String description, List<String> subnetIds,
                                           Map<String, String> tags, String region) {
        String name = required(requested);
        if (!NAME.matcher(name).matches()) {
            throw invalid("SubnetGroupName must begin with a letter, contain only ASCII letters, digits and hyphens,"
                    + " and neither end with a hyphen nor contain two consecutive hyphens.");
        }
        if (DEFAULT.equals(name) || groups.get(key(region, name)).isPresent()) {
            throw new AwsException("SubnetGroupAlreadyExistsFault", "Subnet group " + name + " already exists.", 400);
        }
        SubnetGroup group = new SubnetGroup();
        group.setName(name);
        group.setArn(arn(region, name));
        group.setDescription(description);
        place(group, subnetIds, region);
        group.setTags(tags);
        save(group, region);
        LOG.infov("MemoryDB subnet group {0} created in {1}", name, group.getVpcId());
        return group;
    }

    /** The group {@code requested} of the caller, or without one all of them, the default one first. */
    public Collection<SubnetGroup> describe(String requested, String region) {
        if (requested != null && !requested.isBlank()) {
            return List.of(get(requested, region));
        }
        List<SubnetGroup> all = new ArrayList<>();
        find(DEFAULT, region).ifPresent(all::add);
        groups.scan(key -> key.startsWith(region + ":") && !key.equals(key(region, DEFAULT))).forEach(all::add);
        return all;
    }

    public SubnetGroup get(String requested, String region) {
        String name = required(requested);
        return find(name, region).orElseThrow(() -> new AwsException("SubnetGroupNotFoundFault",
                "Subnet group " + name + " not found.", 400));
    }

    /** Changes the description, and with {@code subnetIds} the subnets, which stay in the group's VPC. */
    public synchronized SubnetGroup update(String requested, String description, List<String> subnetIds,
                                           String region) {
        SubnetGroup group = get(requested, region);
        if (description == null && subnetIds.isEmpty()) {
            throw invalid("No modifications were requested.");
        }
        if (!subnetIds.isEmpty()) {
            place(group, subnetIds, region);
        }
        if (description != null) {
            group.setDescription(description);
        }
        save(group, region);
        return group;
    }

    /** Deletes a group unless {@code inUse}, asked once it is known to be there, says that a cluster is in it. */
    public synchronized SubnetGroup delete(String requested, String region, BooleanSupplier inUse) {
        SubnetGroup group = get(requested, region);
        if (DEFAULT.equals(group.getName())) {
            throw invalid("The default subnet group cannot be deleted.");
        }
        if (inUse.getAsBoolean()) {
            throw new AwsException("SubnetGroupInUseFault",
                    "Subnet group " + group.getName() + " is associated with one or more clusters.", 400);
        }
        groups.delete(key(region, group.getName()));
        LOG.infov("MemoryDB subnet group {0} deleted", group.getName());
        return group;
    }

    /** Runs {@code store}, which stores a cluster in the group {@code name}, while that group cannot be deleted. */
    synchronized void join(String name, String region, Runnable store) {
        get(name, region);
        store.run();
    }

    /** The tags stored for the group {@code arn} names, read for IAM, so without creating the default VPC. */
    Map<String, String> storedTags(String arn, String region) {
        return groups.scan(key -> key.startsWith(region + ":")).stream().filter(group -> arn.equals(group.getArn()))
                .findFirst().map(SubnetGroup::getTags).orElse(Map.of());
    }

    void save(SubnetGroup group, String region) {
        groups.put(key(region, group.getName()), group);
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
        SubnetGroup group = groups.getForAccount(accountId, key(region, name))
                .filter(stored -> inItsVpc(stored, accountId, region)).orElse(null);
        if (group != null) {
            return vpcs.in(accountId, region, group.getVpcId(), group.getSubnetAvailabilityZones().keySet());
        }
        return DEFAULT.equals(name) ? vpcs.in(accountId, region, null, List.of())
                : vpcs.withoutItsSubnetGroup("MemoryDB cluster " + cluster + " of account " + accountId, name);
    }

    Optional<SubnetGroup> find(String name, String region) {
        Optional<SubnetGroup> stored = groups.get(key(region, name));
        return stored.filter(group -> inItsVpc(group, regionResolver.getAccountId(), region))
                .or(() -> DEFAULT.equals(name) ? builtinDefault(region, stored) : Optional.empty());
    }

    /** Whether {@code stored} still tells its VPC, as a default group does not once the default VPC is made again. */
    private boolean inItsVpc(SubnetGroup stored, String accountId, String region) {
        return !DEFAULT.equals(stored.getName()) || ec2.defaultVpcIdOf(accountId, region).equals(stored.getVpcId());
    }

    /**
     * The default VPC with its default subnets, described and tagged as {@code stored} for an earlier default VPC is;
     * empty for a Region whose default VPC or those are deleted.
     */
    private Optional<SubnetGroup> builtinDefault(String region, Optional<SubnetGroup> stored) {
        List<Subnet> subnets = ec2.describeSubnets(region, List.of(), Map.of("default-for-az", List.of("true")));
        if (subnets.isEmpty()) {
            return Optional.empty();
        }
        SubnetGroup group = new SubnetGroup();
        group.setName(DEFAULT);
        group.setArn(arn(region, DEFAULT));
        group.setVpcId(subnets.getFirst().getVpcId());
        group.setSubnetAvailabilityZones(zones(subnets, subnets.stream().map(Subnet::getSubnetId).sorted().toList()));
        stored.ifPresent(before -> {
            group.setDescription(before.getDescription());
            group.setTags(before.getTags());
        });
        return Optional.of(group);
    }

    /** Puts {@code group} in {@code subnetIds}, the caller's own and all in one VPC, the group's when it has one. */
    private void place(SubnetGroup group, List<String> subnetIds, String region) {
        if (subnetIds.isEmpty()) {
            throw invalid("SubnetIds is required.");
        }
        List<Subnet> subnets = ec2.describeSubnets(region, subnetIds, Map.of());
        Map<String, String> zones = zones(subnets, subnetIds);
        List<String> missing = subnetIds.stream().filter(id -> !zones.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw invalid("The provided input subnet ids are invalid : " + missing + ".");
        }
        String vpc = group.getVpcId() != null ? group.getVpcId() : subnets.getFirst().getVpcId();
        List<String> elsewhere = subnets.stream().filter(subnet -> !vpc.equals(subnet.getVpcId()))
                .map(Subnet::getSubnetId).toList();
        if (!elsewhere.isEmpty()) {
            throw new AwsException("InvalidSubnet", "Subnets " + elsewhere + " are not in the VPC " + vpc + ".", 400);
        }
        group.setVpcId(vpc);
        group.setSubnetAvailabilityZones(zones);
    }

    private static Map<String, String> zones(List<Subnet> subnets, List<String> order) {
        Map<String, String> zones = new LinkedHashMap<>();
        order.forEach(id -> subnets.stream().filter(subnet -> id.equals(subnet.getSubnetId())).findFirst()
                .ifPresent(subnet -> zones.put(id, subnet.getAvailabilityZone())));
        return zones;
    }

    private static String required(String requested) {
        if (requested == null || requested.isBlank()) {
            throw invalid("SubnetGroupName is required.");
        }
        return stored(requested);
    }

    private String arn(String region, String name) {
        return regionResolver.buildArn("memorydb", region, MemoryDbResourceType.SUBNET_GROUP.resource(name));
    }

    private static String key(String region, String name) {
        return region + ":" + name;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }
}
