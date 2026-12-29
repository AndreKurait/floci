package io.floci.aws.services.ec2;

import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ec2.model.Ec2PlacementGroup;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.services.ec2.model.VpcPeeringConnectionVpcInfo;
import io.floci.aws.services.iam.PassedRoleLookup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Resolves EC2 names, key pair ids, attachments, and IAM instance profile and network ACL associations, the VPC a
 * request reaches through the peering connection it names and the resources it reaches through another association,
 * finds the resources other accounts share with the caller, and reads the tags of the resource an ARN names.
 */
@ApplicationScoped
public class Ec2StoredResourceArns implements StoredResourceArns, PassedRoleLookup {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder().build();

    private final Ec2Service ec2;
    private final RegionResolver regionResolver;
    // Null on the hand-built ones, which read no pools.
    @Inject
    Instance<Ec2IpamService> ipams;
    // Null on the hand-built ones, which hold no placement groups.
    @Inject
    Instance<Ec2PlacementGroupService> placementGroups;
    // Null on the hand-built ones, which hand no addresses over.
    @Inject
    Instance<Ec2AddressTransferService> addressTransfers;

    @Inject
    public Ec2StoredResourceArns(Ec2Service ec2, RegionResolver regionResolver) {
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "ec2";
    }

    @Override
    public Map<String, String> storedTags(String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String[] parts = arn.resource().split("/", 2);
        if (!"ec2".equals(arn.service()) || parts.length != 2 || parts[1].isEmpty()
                || resource.contains("*") || resource.contains("?")) {
            return Map.of();
        }
        String account = arn.accountId().isEmpty() ? regionResolver.getAccountId() : arn.accountId();
        String region = arn.region().isEmpty() ? regionResolver.getRegion() : arn.region();
        if (Ec2ResourceType.KEY_PAIR.stem().equals(parts[0])) {
            // Its ARN ends in its name, which may read as another type's id, and its tags are kept under its id.
            return ec2.keyPairId(account, region, parts[1]).map(id -> tags(ec2.resourceTags(account, region, id)))
                    .orElse(Map.of());
        }
        Optional<Ec2PlacementGroup> group = Ec2ResourceType.PLACEMENT_GROUP.stem().equals(parts[0])
                ? placementGroups().flatMap(groups -> groups.held(region, parts[1])) : Optional.empty();
        if (group.isPresent()) {
            return group.get().tags();
        }
        if (Ec2ResourceType.INSTANCE.stem().equals(parts[0]) || parts[1].startsWith("i-")) {
            AwsArnUtils.Arn resolved = AwsArnUtils.Arn.of("ec2", region, account, arn.resource());
            return arn.partition().equals(resolved.partition())
                    ? ec2.storedInstanceTags(resolved.toString()) : Map.of();
        }
        // The ARN of an IPAM, of its scopes and of its pools names no Region.
        return tags(arn.region().isEmpty() && parts[0].startsWith("ipam")
                ? ec2.tagsInAnyRegion(account, parts[1]) : ec2.resourceTags(account, region, parts[1]));
    }

    private Optional<Ec2PlacementGroupService> placementGroups() {
        return placementGroups == null || !placementGroups.isResolvable() ? Optional.empty()
                : Optional.of(placementGroups.get());
    }

    private static Map<String, String> tags(List<Tag> held) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : held) {
            tags.put(tag.getKey(), tag.getValue() == null ? "" : tag.getValue());
        }
        return tags;
    }

    @Override
    public Optional<String> shared(String arn) {
        AwsArnUtils.Arn named = AwsArnUtils.parse(arn);
        String[] parts = named.resource().split("/", 2);
        if (parts.length != 2 || named.accountId().isEmpty()) {
            return Optional.empty();
        }
        if (Ec2ResourceType.IPAM_POOL.stem().equals(parts[0])) {
            return ipams == null || !ipams.isResolvable() ? Optional.empty()
                    : ipams.get().sharedPoolArn(named.accountId(), parts[1]);
        }
        return ec2.sharedResourceArn(named.accountId(), named.region(), parts[0], parts[1]);
    }

    /** Only what its owner shares: any other resource of another account stays that account's to allow. */
    @Override
    public boolean reachedInItsAccount(String arn, String accountId) {
        AwsArnUtils.Arn named = AwsArnUtils.parse(arn);
        return shared(new AwsArnUtils.Arn(named.partition(), named.service(), named.region(), accountId,
                named.resource()).toString()).filter(arn::equals).isPresent();
    }

    /**
     * By the prefix of the id; the ARN of a key pair or a placement group ends in its name, which the caller's one of
     * that id gives.
     */
    @Override
    public Optional<Identified> identified(String id, String region) {
        Optional<String> type = Ec2IdTypes.of(id);
        if (type.filter(Ec2ResourceType.KEY_PAIR.typeName()::equals).isPresent()) {
            return ec2.keyPairArn(region, id).map(arn -> new Identified(type.get(),
                    AwsArnUtils.parse(arn).resourceAfterType()));
        }
        if (type.filter(Ec2ResourceType.PLACEMENT_GROUP.typeName()::equals).isPresent()) {
            return placementGroups().flatMap(groups -> groups.heldById(region, id))
                    .map(group -> new Identified(type.get(), group.groupName()));
        }
        return type.map(known -> new Identified(known, id));
    }

    /** EC2 knows the resources it holds untagged too ({@link Ec2Service#holdsResource}). */
    @Override
    public Optional<Boolean> holds(String resource) {
        Optional<Boolean> tagged = StoredResourceArns.super.holds(resource);
        if (tagged.isPresent() || !AwsArnUtils.isArnFor(resource, "ec2")) {
            return tagged;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String[] parts = arn.resource().split("/", 2);
        String region = arn.region().isEmpty() ? regionResolver.getRegion() : arn.region();
        return parts.length == 2 && ec2.holdsResource(region, parts[0], parts[1]) ? Optional.of(true) : tagged;
    }

    /**
     * The VPC an AcceptVpcPeeringConnection request acts on through the peering connection it names
     * ({@code VpcPeeringConnectionId}): the connection's accepter VPC, in its own Region and account, which the VPC
     * Peering Guide's policy granting acceptance "if the VPC has the tag Purpose=Peering" reads, on {@code vpc/*} in
     * the accepting account. None for a connection the caller does not see from the Region, which the handler refuses,
     * and for another member. And what the association a DisassociateAddress, DisassociateRouteTable,
     * ReplaceRouteTableAssociation or DisassociateVpcCidrBlock request names ({@code AssociationId}) links
     * ({@link Ec2Service#associationArns}), the network interface the permission a DeleteNetworkInterfacePermission
     * request names is on, and the gateway of an AssociateRouteTable request, whose {@code GatewayId} is of either kind.
     * And the license configurations an instance a StartInstances request names was launched under, which starting it
     * uses again.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        if ("AssociationId".equals(member)) {
            return ec2.associationArns(region, value);
        }
        if ("GatewayId".equals(member)) {
            return Ec2Service.gatewayType(value).map(type -> AwsArnUtils.Arn.of("ec2", region,
                    regionResolver.getAccountId(), type.prefix() + value).toString()).stream().toList();
        }
        if ("InstanceIds[]".equals(member)) {
            return ec2.instanceLicenseArns(region, value);
        }
        if ("NetworkInterfacePermissionId".equals(member)) {
            return ec2.networkInterfacePermissionArns(region, value);
        }
        if (!"VpcPeeringConnectionId".equals(member)) {
            return List.of();
        }
        Object held = ec2.heldResources(region, "vpc-peering-connection", List.of(value)).get(value);
        VpcPeeringConnectionVpcInfo accepter = held instanceof VpcPeeringConnection pcx
                ? pcx.getAccepterVpcInfo() : null;
        if (accepter == null || !isSet(accepter.getVpcId()) || !isSet(accepter.getOwnerId())
                || !isSet(accepter.getRegion())) {
            return List.of();
        }
        return List.of(AwsArnUtils.Arn.of("ec2", accepter.getRegion(), accepter.getOwnerId(),
                Ec2ResourceType.VPC.prefix() + accepter.getVpcId()).toString());
    }

    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if ((Ec2ResourceType.INSTANCE.stem().equals(type) || Ec2ResourceType.NETWORK_INTERFACE.stem().equals(type))
                && names.size() == 1) {
            Ec2ResourceType resourceType = Ec2ResourceType.INSTANCE.stem().equals(type)
                    ? Ec2ResourceType.INSTANCE : Ec2ResourceType.NETWORK_INTERFACE;
            return ec2.networkInterfaceAttachmentArns(region, names.getFirst()).stream()
                    .filter(arn -> AwsArnUtils.parse(arn).resource().startsWith(resourceType.prefix()))
                    .findFirst();
        }
        return find(type, names, region);
    }

    /**
     * A security group a request acts on by {@code GroupName} (the table's {@code find}), as the call resolves it: the
     * group {@code accountId}'s default VPC holds under that name, read as IAM's reads must and recorded for the
     * request ({@link Ec2Service#authorizationGroupIdByName}), so the ARN checked is the group the call acts on and the
     * one IAM's derived {@code GroupId} names. A name naming no group leaves the ARN open, and the call refuses the
     * name. A group the request makes (CreateSecurityGroup) is never an existing one: a name is unique only in its
     * VPC, and the create may name another VPC, so its ARN stays open.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region,
                                          String accountId, boolean made) {
        if (Ec2ResourceType.SECURITY_GROUP.stem().equals(type) && List.of("GroupName").equals(members)
                && names.size() == 1) {
            if (made || accountId == null) {
                return Optional.empty();
            }
            String name = names.getFirst();
            return RequestScopes.callAs(accountId, region, () -> ec2.authorizationGroupIdByName(region, name))
                    .map(id -> AwsArnUtils.Arn.of("ec2", region, accountId,
                            Ec2ResourceType.SECURITY_GROUP.prefix() + id).toString());
        }
        return findByMembers(type, members, names, region);
    }

    /**
     * As {@link #findByMembers(String, List, String)}, and the instance an IAM instance profile association links,
     * which ReplaceIamInstanceProfileAssociation and DisassociateIamInstanceProfile name by its {@code AssociationId},
     * and the subnet a network ACL association links, which ReplaceNetworkAclAssociation names so, or that of an IPv6
     * block, which DisassociateSubnetCidrBlock does, as EC2 holds each for the caller; none for an association it does
     * not hold, which the handler refuses. And the key pair a {@code KeyPairId} names, whose ARN ends in its name
     * (DeleteKeyPair), and the placement group a {@code GroupId} does, whose ARN does too (RunInstances'
     * {@code Placement.GroupId}), and the Elastic IP an AcceptAddressTransfer request names by its address, in the
     * caller's account, whose it becomes.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        boolean association = List.of("AssociationId").equals(members) && names.size() == 1;
        if (association && "instance".equals(type)) {
            return ec2.iamInstanceProfileAssociationInstanceArn(region, names.getFirst());
        }
        if (association && "subnet".equals(type)) {
            return ec2.networkAclAssociationSubnetArn(region, names.getFirst())
                    .or(() -> ec2.cidrBlockAssociationSubnetArn(region, names.getFirst()));
        }
        if (List.of("KeyPairId").equals(members) && names.size() == 1
                && Ec2ResourceType.KEY_PAIR.stem().equals(type)) {
            return ec2.keyPairArn(region, names.getFirst());
        }
        if (Ec2ResourceType.ELASTIC_IP.stem().equals(type) && List.of("Address").equals(members)
                && names.size() == 1) {
            return addressTransfers == null || !addressTransfers.isResolvable() ? Optional.empty()
                    : addressTransfers.get().offeredAllocation(region, names.getFirst())
                            .map(id -> AwsArnUtils.Arn.of("ec2", region, regionResolver.getAccountId(),
                                    Ec2ResourceType.ELASTIC_IP.prefix() + id).toString());
        }
        if (Ec2ResourceType.PLACEMENT_GROUP.stem().equals(type) && names.size() == 1) {
            return placementGroups().flatMap(groups -> groups.heldById(region, names.getFirst()))
                    .map(Ec2PlacementGroup::arn);
        }
        return findByMembers(type, names, region);
    }

    /**
     * Of the data of the version of a launch template a launch names by its id, its name and its version, what the
     * launch takes beside its own parameters ({@link Ec2LaunchTemplateInputs#taken}), as RunInstances applies it.
     */
    @Override
    public Optional<JsonNode> parameters(String type, Map<String, String> names, Map<String, String> request,
                                         String region) {
        if (!Ec2ResourceType.LAUNCH_TEMPLATE.stem().equals(type)) {
            return Optional.empty();
        }
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        return ec2.heldLaunchTemplateData(region, names.get("LaunchTemplateId"), names.get("LaunchTemplateName"),
                names.get("Version")).map(data -> MAPPER.valueToTree(groupsById(Ec2LaunchTemplateInputs.taken(data,
                        Ec2LaunchTemplateInputs.primaryFirst(sent)), region)));
    }

    /**
     * {@code taken} with the security groups it gives by name among those by ID, each the one the launch then takes
     * ({@link Ec2Service#authorizationGroupIdByName}). A name of none is left out: the launch refuses it.
     */
    private LaunchTemplateData groupsById(LaunchTemplateData taken, String region) {
        List<String> groups = new ArrayList<>(taken.getSecurityGroupIds());
        taken.getSecurityGroups().forEach(name ->
                ec2.authorizationGroupIdByName(region, name).ifPresent(groups::add));
        taken.setSecurityGroupIds(groups.stream().distinct().toList());
        taken.setSecurityGroups(List.of());
        return taken;
    }

    /**
     * The launches of a CreateFleet request ({@link Ec2LaunchTemplateInputs#fleetConfigs}), one for each override of
     * each config, or for a config giving none, each from the version of the launch template its config names, with
     * what it takes from that version's data ({@link Ec2LaunchTemplateInputs#fleetTaken}), as the fleet applies them,
     * and, for each its target capacity reaches ({@link #fleetLaunches}), what it uses beside them ({@link #using}).
     * A config naming no template the caller holds is left out.
     */
    @Override
    public List<StoredResourceArns.Launch> launches(String operation, String type, Map<String, String> request,
                                                   String region) {
        if (!"ec2:CreateFleet".equals(operation) || !"launch-template".equals(type)) {
            return List.of();
        }
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        // Launched only where every config's template is held, so the launches line up with these positions.
        Map<Integer, FleetLaunch> reached = fleetLaunches(request, region);
        List<StoredResourceArns.Launch> launches = new ArrayList<>();
        for (Ec2LaunchTemplateInputs.FleetConfig config : fleetConfigs(sent)) {
            Optional<LaunchTemplateData> data = ec2.heldLaunchTemplateData(region, config.launchTemplateId(),
                    config.launchTemplateName(), config.version());
            if (data.isEmpty()) {
                continue;
            }
            Map<String, String> names = new LinkedHashMap<>();
            putIfSent(names, "LaunchTemplateId", config.launchTemplateId());
            putIfSent(names, "LaunchTemplateName", config.launchTemplateName());
            putIfSent(names, "Version", config.version());
            for (Ec2LaunchTemplateInputs.FleetOverride override : config.launches()) {
                JsonNode parameters = MAPPER.valueToTree(groupsById(
                        Ec2LaunchTemplateInputs.fleetTaken(data.get(), override), region));
                launches.add(reached.containsKey(launches.size())
                        ? using(Map.copyOf(names), parameters, reached.get(launches.size()), region)
                        : new StoredResourceArns.Launch(Map.copyOf(names), parameters));
            }
        }
        return List.copyOf(launches);
    }

    /**
     * A launch of a CreateFleet request with what it uses beside what it takes from its template, as a RunInstances
     * request naming that template would ({@link #used}, {@link #made}), as its handler launches it
     * ({@link Ec2Service#runInstances}): the network interfaces it makes, a fleet's launch being given none its
     * template names, the primary one in the subnet, VPC and zone it is placed in
     * ({@link Ec2LaunchTemplateInputs#fleetPlacement}); the {@code default} security group of the VPC of each its
     * template gives no group; and the volumes its image and its template give it in that zone, those of the devices
     * its override maps aside, which are the request's own ({@link #fleetVolumes}).
     */
    private StoredResourceArns.Launch using(Map<String, String> names, JsonNode parameters, FleetLaunch launch,
                                            String region) {
        Ec2LaunchTemplateInputs.FleetPlacement placed = Ec2LaunchTemplateInputs.fleetPlacement(launch.template(),
                launch.override());
        Optional<Ec2Service.LaunchPlacement> placement = ec2.launchPlacement(region, placed.subnetId(),
                placed.availabilityZone(), null);
        Map<String, List<Used>> used = new LinkedHashMap<>();
        Map<String, List<Object>> made = new LinkedHashMap<>();
        List<LaunchTemplateData.NetworkInterface> further = launch.template().furtherNetworkInterfaces().stream()
                .filter(networkInterface -> !networkInterface.existing()).toList();
        used.put("network-interface", List.of(Used.made()));
        made.put("network-interface", madeInterfaces(placement, launch.template().effectiveAssociatePublicIpAddress(),
                further, region));
        Set<String> defaults = new LinkedHashSet<>(furtherDefaultGroups(further, placement, region));
        LaunchTemplateData taken = Ec2LaunchTemplateInputs.fleetTaken(launch.template(), launch.override());
        if (taken.getSecurityGroupIds().isEmpty() && taken.getSecurityGroups().isEmpty()) {
            ec2.launchDefaultSecurityGroupId(region, placed.subnetId(), placed.availabilityZone(), null)
                    .ifPresent(defaults::add);
        }
        if (!defaults.isEmpty()) {
            used.put("security-group", defaults.stream().map(Used::new).toList());
        }
        List<Object> volumes = fleetMappings(launch).<List<Object>>map(mappings -> ec2.launchVolumesBeside(
                region, fleetImageId(launch), mappings,
                placement.map(Ec2Service.LaunchPlacement::availabilityZone).orElse(null),
                launch.override().blockDeviceMappings()).stream()
                .<Object>map(Ec2Service::iamReadVolume).toList()).orElse(List.of());
        if (!volumes.isEmpty()) {
            used.put("volume", List.of(Used.made()));
            made.put("volume", volumes);
        }
        return new StoredResourceArns.Launch(names, parameters, Map.copyOf(used), Map.copyOf(made));
    }

    private static void putIfSent(Map<String, String> names, String member, String value) {
        if (value != null) {
            names.put(member, value);
        }
    }

    /**
     * The resources RunInstances uses beside those its request names by ID and those its launch template gives, as the
     * launch applies them ({@link Ec2Service#runInstances}): the security groups the request gives by name, each the
     * one the launch then takes ({@link Ec2Service#authorizationGroupIdByName}); the {@code default} security group of
     * the launch's VPC where it has no group of its own or of its template's and is placed on no existing network
     * interface, which brings its own, and that of the VPC of each further interface it makes without a group; the
     * network interfaces it makes; and the root volume each launch makes from its EBS-backed image; and the volumes a
     * CreateFleet request's overrides define ({@link #fleetVolumes}). None for another operation, or another type.
     */
    @Override
    public List<Used> used(String operation, String type, Map<String, String> request, String region) {
        if ("ec2:CreateFleet".equals(operation)) {
            return Ec2ResourceType.VOLUME.stem().equals(type) && !fleetVolumes(request, region).isEmpty()
                    ? List.of(Used.made()) : List.of();
        }
        if (!"ec2:RunInstances".equals(operation)) {
            return List.of();
        }
        Launch launch = launch(request, region);
        return switch (ArnResourcePrefix.forStem(Ec2ResourceType.values(), type)) {
            case VOLUME -> List.of(Used.made());
            case NETWORK_INTERFACE -> launch.existingInterface() != null && launch.further().isEmpty() ? List.of()
                    : List.of(Used.made());
            case SECURITY_GROUP -> usedGroups(launch, region).stream().map(Used::new).toList();
            case null, default -> List.of();
        };
    }

    private Set<String> usedGroups(Launch launch, String region) {
        Set<String> groups = new LinkedHashSet<>();
        Ec2LaunchTemplateInputs.requestSecurityGroupNames(launch.sent()).forEach(name ->
                ec2.authorizationGroupIdByName(region, name).ifPresent(groups::add));
        if (launch.existingInterface() == null && !Ec2LaunchTemplateInputs.givesSecurityGroups(launch.sent())
                && (launch.taken() == null || launch.taken().getSecurityGroupIds().isEmpty()
                && launch.taken().getSecurityGroups().isEmpty())) {
            ec2.launchDefaultSecurityGroupId(region, launch.subnetId(),
                    launch.sent().getFirst("Placement.AvailabilityZone"), launch.sent().getFirst("Placement.HostId"))
                    .ifPresent(groups::add);
        }
        if (!launch.further().isEmpty()) {
            groups.addAll(furtherDefaultGroups(launch.further(), placement(launch, region), region));
        }
        return groups;
    }

    /**
     * Where a launch is placed. Placed on an existing interface, it is in that interface's subnet, and refused where it
     * names one the caller holds none under, making nothing.
     */
    private Optional<Ec2Service.LaunchPlacement> placement(Launch launch, String region) {
        String subnetId = launch.subnetId();
        if (launch.existingInterface() != null) {
            Optional<String> held = ec2.heldInterfaceSubnetId(region, launch.existingInterface());
            if (held.isEmpty()) {
                return Optional.empty();
            }
            subnetId = held.get();
        }
        return ec2.launchPlacement(region, subnetId, launch.sent().getFirst("Placement.AvailabilityZone"),
                launch.sent().getFirst("Placement.HostId"));
    }

    /** The {@code default} group of the VPC of each interface of {@code further} that gives no group. */
    private Set<String> furtherDefaultGroups(List<LaunchTemplateData.NetworkInterface> further,
                                             Optional<Ec2Service.LaunchPlacement> placement, String region) {
        return further.stream().filter(networkInterface -> networkInterface.getGroups().isEmpty())
                .flatMap(networkInterface -> furtherSubnetId(networkInterface, placement).stream())
                .flatMap(subnetId -> ec2.launchDefaultSecurityGroupId(region, subnetId, null, null).stream())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** The subnet a launch makes a further interface in: the one that names, else that of the primary one. */
    private static Optional<String> furtherSubnetId(LaunchTemplateData.NetworkInterface networkInterface,
                                                    Optional<Ec2Service.LaunchPlacement> placement) {
        return isSet(networkInterface.getSubnetId()) ? Optional.of(networkInterface.getSubnetId())
                : placement.map(Ec2Service.LaunchPlacement::subnetId);
    }

    /**
     * The interfaces a launch makes, as IAM reads them ({@link Ec2Service#launchInterface}): the primary one, which
     * {@code primary} places and {@code publicAddress} gives a public address or not, null for neither, first.
     */
    private List<Object> madeInterfaces(Optional<Ec2Service.LaunchPlacement> primary, Boolean publicAddress,
                                        List<LaunchTemplateData.NetworkInterface> further, String region) {
        List<Object> made = new ArrayList<>();
        primary.map(placed -> Ec2Service.launchInterface(placed, publicAddress)).ifPresent(made::add);
        made.addAll(furtherMade(primary, further, region));
        return List.copyOf(made);
    }

    private List<Object> furtherMade(Optional<Ec2Service.LaunchPlacement> placement,
                                     List<LaunchTemplateData.NetworkInterface> further, String region) {
        return further.stream().flatMap(networkInterface -> furtherSubnetId(networkInterface, placement).stream()
                .flatMap(subnetId -> ec2.launchPlacement(region, subnetId, null, null).stream())
                .<Object>map(placed -> Ec2Service.launchInterface(placed,
                        networkInterface.getAssociatePublicIpAddress()))).toList();
    }

    /**
     * The resources RunInstances makes, each as EC2 will hold it once made ({@link Ec2Service#runInstances}): its
     * instances, of the type, the options, the market and the instance profile the request gives, else its launch
     * template's, as the handler applies them ({@link Ec2InstanceLaunchSettings#ofLaunch}), in the zone it is placed in
     * ({@link Ec2Service#launchPlacement}), of the tenancy it names ({@link Ec2Service#launchInstance}), one standing
     * for them all as each holds the same keys; the network interfaces it makes, the primary one, where it is placed
     * on none, in the subnet, VPC and zone it is placed in; and each volume its image and block device mappings give
     * it, in that zone ({@link Ec2Service#launchVolumes}); the volume a CreateVolume makes; and the instances a
     * CreateFleet request launches ({@link #fleetInstances}) and the volumes its overrides define
     * ({@link #fleetVolumes}); and the key pair a CreateKeyPair makes, of the type it gives, else {@code rsa}, as its
     * handler makes it ({@link Ec2Service#createKeyPair}), and the placement group a CreatePlacementGroup does. None
     * for another operation, or another type.
     */
    @Override
    public List<Object> made(String operation, String type, Map<String, String> request, String region) {
        if ("ec2:CreateKeyPair".equals(operation) && Ec2ResourceType.KEY_PAIR.stem().equals(type)) {
            // One without a name is refused; a stack's request, known by some of its members alone, gives none here.
            return !isSet(request.get("KeyName")) ? List.of()
                    : List.of(Ec2Service.iamReadKeyPair(request.get("KeyName"),
                            request.getOrDefault("KeyType", Ec2Service.DEFAULT_KEY_TYPE)));
        }
        if ("ec2:CreatePlacementGroup".equals(operation) && Ec2ResourceType.PLACEMENT_GROUP.stem().equals(type)) {
            return !isSet(request.get("GroupName")) ? List.of() : List.of(JsonNodeFactory.instance.objectNode()
                    .put("GroupName", request.get("GroupName")).put("Strategy", request.get("Strategy")));
        }
        if ("ec2:CreateVolume".equals(operation) && Ec2ResourceType.VOLUME.stem().equals(type)) {
            return createdVolume(request, region);
        }
        if ("ec2:CreateFleet".equals(operation)) {
            return switch (ArnResourcePrefix.forStem(Ec2ResourceType.values(), type)) {
                case INSTANCE -> fleetInstances(request, region);
                case VOLUME -> fleetVolumes(request, region);
                case null, default -> List.of();
            };
        }
        if (!"ec2:RunInstances".equals(operation) || !Ec2ResourceType.INSTANCE.stem().equals(type)
                && !Ec2ResourceType.VOLUME.stem().equals(type)
                && !Ec2ResourceType.NETWORK_INTERFACE.stem().equals(type)) {
            return List.of();
        }
        Launch launch = launch(request, region);
        Optional<Ec2Service.LaunchPlacement> placement = placement(launch, region);
        boolean refused = launch.existingInterface() != null && placement.isEmpty();
        if (Ec2ResourceType.INSTANCE.stem().equals(type)) {
            // A launch onto a host it names is of host tenancy unless it names its tenancy (Ec2Service#runInstances).
            String tenancy = isSet(request.get("Placement.Tenancy")) ? request.get("Placement.Tenancy")
                    : isSet(request.get("Placement.HostId")) ? "host" : null;
            Ec2InstanceLaunchSettings settings = Ec2InstanceLaunchSettings.ofLaunch(launch.sent(), null,
                    launch.template());
            return List.of(Ec2Service.iamReadInstance(Ec2Service.launchInstance(
                    Ec2LaunchTemplateInputs.instanceType(launch.sent(), launch.taken()), settings,
                    Ec2Service.instancePlacement(region, placement.map(Ec2Service.LaunchPlacement::availabilityZone)
                            .orElse(null), tenancy, null),
                    Ec2LaunchTemplateInputs.launchMetadataOptions(launch.template(),
                            Ec2LaunchTemplateInputs.metadataOptions(launch.sent(), "MetadataOptions."))),
                    launch.marketType(), profileArn(launch.sent(), launch.template())));
        }
        if (refused) {
            return List.of();
        }
        if (Ec2ResourceType.NETWORK_INTERFACE.stem().equals(type)) {
            return launch.existingInterface() != null ? furtherMade(placement, launch.further(), region)
                    : madeInterfaces(placement, launch.publicAddress(), launch.further(), region);
        }
        Optional<List<LaunchTemplateData.BlockDeviceMapping>> mappings = Ec2LaunchTemplateInputs.appliedMappings(
                launch.template(), Ec2LaunchTemplateInputs.blockDeviceMappings(launch.sent(), ""));
        if (mappings.isEmpty()) {
            return List.of();
        }
        String imageId = isSet(request.get("ImageId")) ? request.get("ImageId")
                : launch.taken() == null ? null : launch.taken().getImageId();
        List<Object> made = new ArrayList<>();
        for (Volume volume : ec2.launchVolumes(region, imageId, mappings.get(),
                placement.map(Ec2Service.LaunchPlacement::availabilityZone).orElse(null))) {
            made.add(Ec2Service.iamReadVolume(volume));
        }
        return List.copyOf(made);
    }

    /**
     * The volume a CreateVolume makes, as EC2 will hold it ({@link Ec2Service#plannedVolume}), from its parameters as
     * its handler reads them, and as IAM reads it ({@link Ec2Service#iamReadVolume}); none where the handler or the
     * create refuses them, which then make nothing.
     */
    private List<Object> createdVolume(Map<String, String> request, String region) {
        Integer size;
        Integer iops;
        Integer throughput;
        try {
            size = handlerInt(request.get("Size"));
            iops = handlerInt(request.get("Iops"));
            throughput = handlerInt(request.get("Throughput"));
        } catch (NumberFormatException refused) {
            return List.of();
        }
        if (size != null && size < 0 || iops != null && iops <= 0
                || (size == null || size == 0) && !isSet(request.get("SnapshotId"))) {
            // As the handler refuses them (requireVolumeSize, and its Iops check): such a create makes nothing. A size
            // of 0 with a snapshot is unset, so the volume takes the snapshot's size. The volume's type and its size's
            // range are checked by the plan itself, as the create checks them.
            return List.of();
        }
        return ec2.plannedVolume(region, request.get("AvailabilityZone"), request.get("VolumeType"),
                        size == null ? 0 : size, "true".equalsIgnoreCase(request.get("Encrypted")),
                        request.get("KmsKeyId"), iops == null ? 0 : iops, throughput, request.get("SnapshotId"))
                .<List<Object>>map(volume -> List.of(Ec2Service.iamReadVolume(volume))).orElse(List.of());
    }

    /** A Query integer as the handler reads it: null for none, refused when it is not one. */
    private static Integer handlerInt(String value) {
        return value == null || value.isBlank() ? null : Integer.valueOf(Integer.parseInt(value));
    }

    /**
     * The instances a CreateFleet request launches, as its handler launches them ({@link #fleetLaunches}): one for each
     * launch, of the type its override gives, else its launch template's
     * ({@link Ec2LaunchTemplateInputs#fleetInstanceType}), of its template's options
     * ({@link Ec2InstanceLaunchSettings#ofTemplate}), in the zone it is placed in ({@link #fleetZone}), of default
     * tenancy, which is all a fleet's launch gives, and of its template's metadata options and instance profile. The
     * Service Reference lists {@code ec2:InstanceMarketType} on no fleet's instance, so none says whether it is a Spot
     * Instance. None where the fleet launches nothing.
     */
    private List<Object> fleetInstances(Map<String, String> request, String region) {
        return fleetLaunches(request, region).values().stream().<Object>map(launch -> Ec2Service.iamReadInstance(
                Ec2Service.launchInstance(
                        Ec2LaunchTemplateInputs.fleetInstanceType(launch.template(), launch.override()),
                        Ec2InstanceLaunchSettings.ofTemplate(launch.template()),
                        Ec2Service.instancePlacement(region, fleetZone(launch, region), null, null),
                        launch.template().getMetadataOptions()), null,
                profileArn(new MultivaluedHashMap<>(), launch.template()))).toList();
    }

    /**
     * The ARN of the instance profile a launch of the parameters {@code sent} from {@code template}, null for none,
     * gives its instances, as its handler reads it: the one the request names, else its template's, by the ARN it
     * gives or by a name the caller's account holds one under. Null where neither names one, and where the handler
     * refuses what they name ({@link Ec2Service#resolveLaunchIamInstanceProfileArn}), which then launches nothing.
     */
    private String profileArn(MultivaluedMap<String, String> sent, LaunchTemplateData template) {
        String name = sent.getFirst("IamInstanceProfile.Name");
        String arn = sent.getFirst("IamInstanceProfile.Arn");
        LaunchTemplateData.IamInstanceProfile given = template == null ? null : template.getIamInstanceProfile();
        if (!isSet(name) && !isSet(arn) && given != null) {
            name = given.getName();
            arn = given.getArn();
        }
        if (isSet(arn)) {
            return isSet(name) ? null : arn;
        }
        try {
            return ec2.resolveLaunchIamInstanceProfileArn(name, null);
        } catch (AwsException refused) {
            // The launch refuses the name the same, making no instance.
            return null;
        }
    }

    /**
     * The volumes the block device mappings of a CreateFleet request's overrides define, as its handler launches them
     * ({@link #fleetLaunches}), each merged over its template's ({@link Ec2LaunchTemplateInputs#launchMappings}): the
     * volumes of the devices its override maps ({@link Ec2Service#launchVolumes}), from the image it launches, in the
     * zone it is placed in ({@link #fleetZone}). Its image's and its template's other volumes are none of the
     * request's own. None where the fleet launches nothing.
     */
    private List<Object> fleetVolumes(Map<String, String> request, String region) {
        List<Object> volumes = new ArrayList<>();
        for (FleetLaunch launch : fleetLaunches(request, region).values()) {
            Ec2LaunchTemplateInputs.FleetOverride override = launch.override();
            if (override.blockDeviceMappings().isEmpty()) {
                continue;
            }
            Optional<List<LaunchTemplateData.BlockDeviceMapping>> mappings = fleetMappings(launch);
            if (mappings.isEmpty()) {
                return List.of();
            }
            for (Volume volume : ec2.launchVolumes(region, fleetImageId(launch), mappings.get(),
                    fleetZone(launch, region), override.blockDeviceMappings())) {
                volumes.add(Ec2Service.iamReadVolume(volume));
            }
        }
        return List.copyOf(volumes);
    }

    /**
     * The block device mappings a fleet's launch applies: its override's merged over its template's
     * ({@link Ec2LaunchTemplateInputs#uncheckedLaunchMappings}); empty where the fleet refuses them, making no volume.
     */
    private static Optional<List<LaunchTemplateData.BlockDeviceMapping>> fleetMappings(FleetLaunch launch) {
        try {
            return Optional.of(Ec2LaunchTemplateInputs.uncheckedLaunchMappings(launch.template(),
                    launch.override().blockDeviceMappings()));
        } catch (AwsException refused) {
            return Optional.empty();
        }
    }

    /**
     * The image a fleet's launch launches: its override's where it gives one that is not blank, else its template's.
     */
    private static String fleetImageId(FleetLaunch launch) {
        return isSet(launch.override().imageId()) ? launch.override().imageId() : launch.template().getImageId();
    }

    /** A launch of a CreateFleet request: one of a config's overrides, with the launch template data it names. */
    private record FleetLaunch(LaunchTemplateData template, Ec2LaunchTemplateInputs.FleetOverride override) {
    }

    /**
     * The instance profile a RunInstances request that names none takes from the launch template version it names, and
     * those of the versions the launches a CreateFleet request may make ({@link #fleetLaunches}) launch from.
     */
    @Override
    public List<String> launchedInstanceProfiles(String operation, Map<String, String> form, String region) {
        Stream<LaunchTemplateData> templates = switch (operation) {
            case "ec2:RunInstances" -> isSet(form.get("IamInstanceProfile.Name"))
                    || isSet(form.get("IamInstanceProfile.Arn")) ? Stream.empty()
                    : Stream.ofNullable(launch(form, region).template());
            case "ec2:CreateFleet" -> fleetLaunches(form, region).values().stream().map(FleetLaunch::template);
            default -> Stream.empty();
        };
        return templates.map(LaunchTemplateData::getIamInstanceProfile).filter(Objects::nonNull)
                .map(profile -> isSet(profile.getArn()) ? profile.getArn() : profile.getName())
                .filter(Ec2StoredResourceArns::isSet).distinct().toList();
    }

    /**
     * The launches a CreateFleet request may make, by their position among its configs' launches: those of an instant
     * fleet until its target capacity, and every one of another, which launches as its instances end and its capacity
     * changes ({@link Ec2FleetRequest#reached}). None where the request is refused: a target capacity that is none, a
     * config naming no launch template the caller holds, or a launch of no type, past its capacity too.
     */
    private Map<Integer, FleetLaunch> fleetLaunches(Map<String, String> request, String region) {
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        List<FleetLaunch> launches = new ArrayList<>();
        for (Ec2LaunchTemplateInputs.FleetConfig config : fleetConfigs(sent)) {
            Optional<LaunchTemplateData> data = ec2.heldLaunchTemplateData(region, config.launchTemplateId(),
                    config.launchTemplateName(), config.version());
            if (data.isEmpty()) {
                return Map.of();
            }
            for (Ec2LaunchTemplateInputs.FleetOverride override : config.launches()) {
                launches.add(new FleetLaunch(data.get(), override));
            }
        }
        if (launches.isEmpty() || launches.stream().map(launch -> Ec2LaunchTemplateInputs.fleetInstanceType(
                launch.template(), launch.override())).anyMatch(kind -> kind == null || kind.isBlank())) {
            return Map.of();
        }
        Map<Integer, FleetLaunch> reached = new LinkedHashMap<>();
        try {
            for (int position : Ec2FleetRequest.reached(sent, launches.stream().map(FleetLaunch::override).toList())) {
                reached.put(position, launches.get(position));
            }
        } catch (AwsException refused) {
            // The fleet refuses the request the same, launching nothing.
            return Map.of();
        }
        return reached;
    }

    /** The configs of a CreateFleet request, none where the fleet refuses one, launching nothing. */
    private static List<Ec2LaunchTemplateInputs.FleetConfig> fleetConfigs(MultivaluedMap<String, String> sent) {
        try {
            return Ec2LaunchTemplateInputs.fleetConfigs(sent);
        } catch (AwsException refused) {
            return List.of();
        }
    }

    /**
     * The zone a fleet's launch is placed in, as its handler places it
     * ({@link Ec2LaunchTemplateInputs#fleetPlacement}); for none, where {@link Ec2Service#launchPlacement} places a
     * launch naming none. Null where the subnet it names is none the caller holds, which refuses the launch.
     */
    private String fleetZone(FleetLaunch launch, String region) {
        Ec2LaunchTemplateInputs.FleetPlacement placed = Ec2LaunchTemplateInputs.fleetPlacement(launch.template(),
                launch.override());
        return ec2.launchPlacement(region, placed.subnetId(), placed.availabilityZone(), null)
                .map(Ec2Service.LaunchPlacement::availabilityZone).orElse(null);
    }

    /**
     * A launch request as the handler reads it: its own parameters ({@code sent}), its launch template's data and what
     * it takes from them ({@link Ec2LaunchTemplateInputs#taken}), null for none, the existing interface it is placed
     * on, its own or its template's, null for none, the subnet it names, its own else its template's primary
     * interface's, whether its primary interface takes a public address, read the same way, null where neither says,
     * and the interfaces it makes beside the primary one.
     */
    private record Launch(MultivaluedMap<String, String> sent, LaunchTemplateData template, LaunchTemplateData taken,
                          String existingInterface, String subnetId, Boolean publicAddress,
                          List<LaunchTemplateData.NetworkInterface> further) {

        /** The market the launch is from: the request's, an empty one its too, else its template's; null for none. */
        private String marketType() {
            String own = sent.getFirst("InstanceMarketOptions.MarketType");
            return own != null || template == null || template.getInstanceMarketOptions() == null ? own
                    : template.getInstanceMarketOptions().getMarketType();
        }
    }

    private Launch launch(Map<String, String> request, String region) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        request.forEach(parameters::putSingle);
        MultivaluedMap<String, String> sent = Ec2LaunchTemplateInputs.primaryFirst(parameters);
        LaunchTemplateData template = ec2.heldLaunchTemplateData(region,
                request.get("LaunchTemplate.LaunchTemplateId"), request.get("LaunchTemplate.LaunchTemplateName"),
                request.get("LaunchTemplate.Version")).orElse(null);
        LaunchTemplateData taken = template == null ? null : Ec2LaunchTemplateInputs.taken(template, sent);
        LaunchTemplateData.NetworkInterface placed = taken == null ? null : taken.primaryNetworkInterface();
        String named = sent.getFirst("NetworkInterface.1.NetworkInterfaceId");
        String existingInterface = isSet(named) ? named
                : placed != null && isSet(placed.getNetworkInterfaceId()) ? placed.getNetworkInterfaceId() : null;
        List<LaunchTemplateData.NetworkInterface> further = placed == null
                ? Ec2LaunchTemplateInputs.furtherInterfaces(sent) : taken.furtherNetworkInterfaces();
        Boolean own = Ec2LaunchTemplateInputs.requestPublicAddress(sent);
        return new Launch(sent, template, taken, existingInterface, launchSubnetId(sent, placed),
                own == null && placed != null ? placed.getAssociatePublicIpAddress() : own,
                further.stream().filter(networkInterface -> !networkInterface.existing()).toList());
    }

    /** The subnet a launch names, as the handler reads it: its own, else its launch template's primary interface's. */
    private static String launchSubnetId(MultivaluedMap<String, String> request,
                                         LaunchTemplateData.NetworkInterface placed) {
        String own = Ec2LaunchTemplateInputs.requestSubnetId(request);
        return own == null && placed != null ? placed.getSubnetId() : own;
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Ec2ResourceType.LAUNCH_TEMPLATE.stem().equals(type) && names.size() == 1
                ? ec2.findLaunchTemplateArn(region, names.getFirst()) : Optional.empty();
    }
}
