package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.core.common.Strings.blankToNull;

/**
 * The RunInstances requests Auto Scaling tries for whoever makes a group launch from a launch template, updates it or
 * refreshes its instances: "we issue an Amazon EC2 RunInstances dry run call to validate whether the user has the
 * required permissions for the action, without actually making the request". One for each launch the group may make:
 * from each launch template with each instance type its overrides name, in each of its subnets, or else its zones. The
 * example policies of the Auto Scaling User Guide limit each of these ("requires that users launch instances into a
 * specific subnet", "using only the t2.micro and t2.small instance types"). An instance type an override chooses by
 * attributes is not one of them: "there is not currently an effective way to completely prevent" those. The instance
 * has the group's own tags for its instances over those of the launch template: "all the tags are merged", and "the tag
 * value from the group takes precedence". Another example wants a tag on it, and only what the template tags is said to
 * need {@code ec2:CreateTags}.
 *
 * @see <a
 *     href="https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-launch-template-permissions.html">
 *     Control Amazon EC2 launch template usage in Auto Scaling groups</a>
 * @see <a href="https://docs.aws.amazon.com/autoscaling/ec2/userguide/ec2-auto-scaling-tagging.html">
 *     Tag Auto Scaling groups and instances</a>
 */
public final class AutoScalingLaunchRequests {

    /** The versions of a launch template that are whichever it has by then. */
    private static final Set<String> MOVING_VERSIONS = Set.of("$Latest", "$Default");
    private static final String FLEET_CONFIG = "LaunchTemplateConfigs.1.";

    private AutoScalingLaunchRequests() {
    }

    /**
     * A launch template as a group names it: by its ID or its name, the version, or null for the default one, and the
     * instance type launched in place of its own, or null for its own.
     */
    public record Template(String id, String name, String version, String instanceType) {

        public Template {
            id = blankToNull(id);
            name = blankToNull(name);
            version = blankToNull(version);
            instanceType = blankToNull(instanceType);
        }

        boolean isNamed() {
            return id != null || name != null;
        }

        /** Whether the version launched from may be another one than when the group was last written. */
        boolean isMoving() {
            return version == null || MOVING_VERSIONS.contains(version);
        }

        private Template launching(String type) {
            return new Template(id, name, version, type);
        }
    }

    /**
     * The launch templates a group launches from that names {@code own}, or the mixed instances policy of
     * {@code mixed} with {@code overrides}: an override launches from its own launch template where it names one, and
     * its own instance type. None where neither is named, as for a group of a launch configuration.
     */
    public static List<Template> launched(Template own, Template mixed, List<Template> overrides) {
        if (own.isNamed()) {
            return List.of(own);
        }
        List<Template> launched = overrides.isEmpty() ? List.of(mixed) : overrides.stream().map(override ->
                override.isNamed() ? override : mixed.launching(override.instanceType())).toList();
        return launched.stream().filter(Template::isNamed).distinct().toList();
    }

    /** The launch templates {@code group} launches from. */
    static List<Template> of(AutoScalingGroup group) {
        MixedInstancesPolicy policy = group.getMixedInstancesPolicy();
        MixedInstancesPolicy.LaunchTemplate mixed = policy == null ? null : policy.getLaunchTemplate();
        MixedInstancesPolicy.LaunchTemplateSpecification base =
                mixed == null ? null : mixed.getLaunchTemplateSpecification();
        return launched(new Template(group.getLaunchTemplateId(), group.getLaunchTemplateName(),
                        group.getLaunchTemplateVersion(), null),
                base == null ? new Template(null, null, null, null) : new Template(base.getLaunchTemplateId(),
                        base.getLaunchTemplateName(), base.getVersion(), null),
                mixed == null || mixed.getOverrides() == null ? List.of() : mixed.getOverrides().stream()
                        .map(override -> new Template(null, null, null, override.getInstanceType())).toList());
    }

    /** The launch templates {@code request} names under {@code prefix}, as CreateAutoScalingGroup names a group's. */
    static List<Template> of(MultivaluedMap<String, String> request, String prefix) {
        String mixed = prefix + "MixedInstancesPolicy.LaunchTemplate.";
        List<Template> overrides = new ArrayList<>();
        for (int position = 1; ; position++) {
            String override = mixed + "Overrides.member." + position + ".";
            if (request.keySet().stream().noneMatch(name -> name.startsWith(override))) {
                break;
            }
            overrides.add(template(request, override + "LaunchTemplateSpecification.",
                    request.getFirst(override + "InstanceType")));
        }
        return launched(template(request, prefix + "LaunchTemplate.", null),
                template(request, mixed + "LaunchTemplateSpecification.", null), overrides);
    }

    /** The launch template whose members {@code request} gives under {@code prefix}. */
    static Template template(MultivaluedMap<String, String> request, String prefix, String instanceType) {
        return new Template(request.getFirst(prefix + "LaunchTemplateId"),
                request.getFirst(prefix + "LaunchTemplateName"), request.getFirst(prefix + "Version"), instanceType);
    }

    /** Of a group's {@code tags} those it gives the instances it launches too. */
    public static Map<String, String> propagated(Map<String, String> tags, Map<String, Boolean> propagateAtLaunch) {
        Map<String, String> propagated = new LinkedHashMap<>(tags);
        propagated.keySet().removeIf(key -> !propagateAtLaunch.getOrDefault(key, false));
        return propagated;
    }

    /**
     * The RunInstances requests for {@code templates} in {@code subnets}, or in {@code zones} where it names none, of
     * a group giving its instances {@code tags}.
     */
    public static List<SentRequest> launches(List<Template> templates, List<String> subnets, List<String> zones,
                                             Map<String, String> tags) {
        String member = subnets.isEmpty() ? "Placement.AvailabilityZone" : "SubnetId";
        List<String> places = subnets.isEmpty() ? zones : subnets;
        Map<String, String> tagged = instanceTags(tags);
        List<SentRequest> launches = new ArrayList<>();
        for (Template template : templates) {
            if (places.isEmpty()) {
                launches.add(new SentRequest(null, launch(template), tagged));
            }
            for (String place : places) {
                Map<String, String> launch = launch(template);
                launch.put(member, place);
                launches.add(new SentRequest(null, launch, tagged));
            }
        }
        return launches;
    }

    /**
     * The CreateFleet requests that launch from {@code templates} right away in {@code subnets}, or in {@code zones}
     * where it names none.
     */
    static List<SentRequest> fleets(List<Template> templates, List<String> subnets, List<String> zones) {
        String member = subnets.isEmpty() ? "AvailabilityZone" : "SubnetId";
        List<String> places = subnets.isEmpty() ? zones : subnets;
        List<SentRequest> fleets = new ArrayList<>();
        for (Template template : templates) {
            if (places.isEmpty()) {
                fleets.add(new SentRequest(null, fleet(template)));
            }
            for (String place : places) {
                Map<String, String> fleet = fleet(template);
                fleet.put(FLEET_CONFIG + "Overrides.1." + member, place);
                fleets.add(new SentRequest(null, fleet));
            }
        }
        return fleets;
    }

    private static Map<String, String> fleet(Template template) {
        Map<String, String> fleet = new LinkedHashMap<>();
        fleet.put("Type", "instant");
        fleet.put("TargetCapacitySpecification.TotalTargetCapacity", "1");
        name(fleet, FLEET_CONFIG + "LaunchTemplateSpecification.", template);
        put(fleet, FLEET_CONFIG + "LaunchTemplateSpecification.Version", template.version());
        put(fleet, FLEET_CONFIG + "Overrides.1.InstanceType", template.instanceType());
        return fleet;
    }

    /** The DescribeLaunchTemplateVersions request that reads the version {@code template} launches from. */
    static SentRequest read(Template template) {
        Map<String, String> read = new LinkedHashMap<>();
        name(read, "", template);
        put(read, "LaunchTemplateVersion.1", template.version());
        return new SentRequest(null, read);
    }

    private static Map<String, String> instanceTags(Map<String, String> tags) {
        Map<String, String> given = new LinkedHashMap<>();
        int position = 0;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            String member = "TagSpecification.1.Tag." + ++position + ".";
            given.put(member + "Key", tag.getKey());
            given.put(member + "Value", tag.getValue());
        }
        if (position > 0) {
            given.put("TagSpecification.1.ResourceType", "instance");
        }
        return given;
    }

    /**
     * What Auto Scaling answers who may not make {@code launch} because of {@code refusal}: "You are not authorized to
     * use launch template", as the guide's troubleshooting page has it, which gives no error code, with "information
     * about the missing permission".
     */
    public static AwsException notAuthorized(SentRequest launch, String refusal) {
        String id = launch.value("LaunchTemplate.LaunchTemplateId");
        return new AwsException("AccessDenied", "You are not authorized to use launch template: "
                + (id != null ? id : launch.value("LaunchTemplate.LaunchTemplateName")) + ". " + refusal, 403);
    }

    private static Map<String, String> launch(Template template) {
        Map<String, String> launch = new LinkedHashMap<>();
        launch.put("MinCount", "1");
        launch.put("MaxCount", "1");
        name(launch, "LaunchTemplate.", template);
        put(launch, "LaunchTemplate.Version", template.version());
        put(launch, "InstanceType", template.instanceType());
        return launch;
    }

    private static void name(Map<String, String> request, String prefix, Template template) {
        put(request, prefix + "LaunchTemplateId", template.id());
        put(request, prefix + "LaunchTemplateName", template.name());
    }

    private static void put(Map<String, String> request, String member, String value) {
        if (value != null) {
            request.put(member, value);
        }
    }
}
