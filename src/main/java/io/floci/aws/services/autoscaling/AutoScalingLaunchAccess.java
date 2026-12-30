package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.autoscaling.AutoScalingLaunchRequests.Template;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Requires of who makes a group launch from a launch template that they may launch from it themselves, as the Auto
 * Scaling User Guide says: "When a user calls the {@code CreateAutoScalingGroup}, {@code UpdateAutoScalingGroup}, or
 * {@code StartInstanceRefresh} APIs, Amazon EC2 Auto Scaling checks their permissions against the version of the launch
 * template that is the latest or default version at that time before proceeding with the request." The launches after
 * it are the service-linked role's. An update or a refresh is checked for the launch template it names, and for the
 * group's own where that is at its latest or default version. An update that gives the group nothing but other sizes
 * is not checked, as {@code SetDesiredCapacity} is not. A launch configuration needs no such right. A
 * {@code LaunchInstances} request needs the right to make a fleet from the group's launch template instead
 * ({@link #requireFleet}). With IAM enforcement off nothing is checked.
 *
 * @see AutoScalingLaunchRequests
 */
@ApplicationScoped
public class AutoScalingLaunchAccess {

    /** What a refresh gives its group, under the names a group's own request gives them. */
    private static final String DESIRED = "DesiredConfiguration.";
    /** All that an update has which changes no more than the sizes of its group. */
    private static final Set<String> SIZES = Set.of("Action", "Version", "AutoScalingGroupName", "MinSize", "MaxSize",
            "DesiredCapacity");

    private final ForwardedRequestAuthorizer requests;
    private final AutoScalingService autoScaling;
    private final RegionResolver regionResolver;
    private final Ec2Service ec2;

    @Inject
    public AutoScalingLaunchAccess(ForwardedRequestAuthorizer requests, AutoScalingService autoScaling,
                                   RegionResolver regionResolver, Ec2Service ec2) {
        this.requests = requests;
        this.autoScaling = autoScaling;
        this.regionResolver = regionResolver;
        this.ec2 = ec2;
    }

    /**
     * Refuses {@code caller} the request for {@code action} with the parameters {@code request} in {@code region}
     * where they may not make a launch it has the group make.
     */
    public void require(Caller caller, String action, MultivaluedMap<String, String> request, String region) {
        if ("LaunchInstances".equals(action)) {
            requireFleet(caller, request, region);
            return;
        }
        for (SentRequest launch : launches(action, request, region)) {
            requests.madeForRefusal(caller, null, "ec2:RunInstances", launch,
                    regionResolver.partitionForRegion(region), region, regionResolver.getAccountId())
                    .ifPresent(refusal -> {
                        throw AutoScalingLaunchRequests.notAuthorized(launch, refusal);
                    });
        }
    }

    /**
     * Refuses {@code caller} a LaunchInstances {@code request} where they may not read the launch template it launches
     * from or make the fleet it launches with: "You must have permissions for the following IAM actions:
     * {@code autoscaling:LaunchInstances}, {@code ec2:CreateFleet}, {@code ec2:DescribeLaunchTemplateVersions}", as the
     * user guide's page on launching instances with synchronous provisioning has it. That list has nothing of what
     * else a fleet made directly is checked for, its launches and the roles it passes. The fleet is checked in each
     * subnet the request may launch in. A group there is none of, or of a launch configuration, is the operation's to
     * refuse.
     */
    private void requireFleet(Caller caller, MultivaluedMap<String, String> request, String region) {
        AutoScalingGroup group = group(request, region);
        List<Template> templates = group == null ? List.of() : AutoScalingLaunchRequests.of(group);
        if (templates.isEmpty()) {
            return;
        }
        templates.forEach(template -> requireOwnAction(caller, "ec2:DescribeLaunchTemplateVersions",
                AutoScalingLaunchRequests.read(template), region));
        AutoScalingLaunchRequests.fleets(templates, launchedIn(group, request, region), group.getAvailabilityZones())
                .forEach(fleet -> requireOwnAction(caller, "ec2:CreateFleet", fleet, region));
    }

    private void requireOwnAction(Caller caller, String operation, SentRequest request, String region) {
        requests.ownActionMadeForRefusal(caller, null, operation, request, regionResolver.partitionForRegion(region),
                region, regionResolver.getAccountId()).ifPresent(refusal -> {
                    throw new AwsException("AccessDenied", refusal, 403);
                });
    }

    /**
     * The subnets a LaunchInstances {@code request} may launch in: those it names, or else those of {@code group}, in
     * the zones it names. None for a group with no subnets, or where the operation refuses the zones.
     */
    private List<String> launchedIn(AutoScalingGroup group, MultivaluedMap<String, String> request, String region) {
        List<String> named = AutoScalingQueryHandler.indexedMembers(request, "SubnetIds");
        List<String> zones = AutoScalingQueryHandler.indexedMembers(request, "AvailabilityZones");
        List<String> zoneIds = AutoScalingQueryHandler.indexedMembers(request, "AvailabilityZoneIds");
        if (!named.isEmpty() || group.getSubnetIds().isEmpty() || zones.isEmpty() && zoneIds.isEmpty()) {
            return named.isEmpty() ? group.getSubnetIds() : named;
        }
        return ec2.subnetMetadata(region, group.getSubnetIds()).stream()
                .filter(subnet -> zones.contains(subnet.getAvailabilityZone())
                        || zoneIds.contains(AvailabilityZoneIds.forZoneName(region, subnet.getAvailabilityZone())))
                .map(Subnet::getSubnetId).toList();
    }

    private List<SentRequest> launches(String action, MultivaluedMap<String, String> request, String region) {
        return switch (action) {
            case "CreateAutoScalingGroup" -> placed(AutoScalingLaunchRequests.of(request, ""), request, null);
            case "UpdateAutoScalingGroup" -> {
                if (SIZES.containsAll(request.keySet())) {
                    yield List.of();
                }
                AutoScalingGroup group = group(request, region);
                List<Template> named = AutoScalingLaunchRequests.of(request, "");
                yield placed(!named.isEmpty() || request.getFirst("LaunchConfigurationName") != null ? named
                        : moving(group), request, group);
            }
            case "StartInstanceRefresh" -> {
                AutoScalingGroup group = group(request, region);
                List<Template> named = refreshed(group, request);
                yield placed(named.isEmpty() ? moving(group) : named, request, group);
            }
            default -> List.of();
        };
    }

    /** The launch templates the desired configuration of a refresh has {@code group} launch from, if it has one. */
    private List<Template> refreshed(AutoScalingGroup group, MultivaluedMap<String, String> request) {
        Template desired = AutoScalingLaunchRequests.template(request, DESIRED + "LaunchTemplate.", null);
        return group == null || !desired.isNamed() && desired.version() == null
                ? AutoScalingLaunchRequests.of(request, DESIRED)
                : List.of(autoScaling.refreshedFrom(group, desired)).stream().filter(Template::isNamed).toList();
    }

    /** A group there is none of is the operation's to refuse. */
    private AutoScalingGroup group(MultivaluedMap<String, String> request, String region) {
        String name = request.getFirst("AutoScalingGroupName");
        return name == null || name.isBlank() ? null : autoScaling.findGroup(region, name);
    }

    private static List<Template> moving(AutoScalingGroup group) {
        return group == null ? List.of()
                : AutoScalingLaunchRequests.of(group).stream().filter(Template::isMoving).toList();
    }

    /**
     * The launches from {@code templates} where the request places the group's instances, or else the group does, with
     * the tags a request creating it, or else the group, gives them.
     */
    private static List<SentRequest> placed(List<Template> templates, MultivaluedMap<String, String> request,
                                            AutoScalingGroup group) {
        Map<String, String> tags = templates.isEmpty() ? Map.of() : group == null
                ? AutoScalingQueryHandler.propagatedTags(request)
                : AutoScalingLaunchRequests.propagated(group.getTags(), group.getTagPropagateAtLaunch());
        List<String> subnets = AutoScalingQueryHandler.commaList(request.getFirst("VPCZoneIdentifier"));
        List<String> zones = AutoScalingQueryHandler.memberList(request, "AvailabilityZones");
        return AutoScalingLaunchRequests.launches(templates,
                subnets.isEmpty() && group != null ? group.getSubnetIds() : subnets,
                zones.isEmpty() && group != null ? group.getAvailabilityZones() : zones, tags);
    }
}
