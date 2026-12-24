package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Auto Scaling of the resources a request names: the group or launch configuration a name names, whose
 * id Auto Scaling minted ({@code autoScalingGroup:<id>:autoScalingGroupName/<name>}), the group an instance or a
 * scaling policy is in, and the tags of a group, which the request-resources table's resource-tag keys for the type
 * take as their values ({@code autoscaling:ResourceTag/<key>}).
 */
@ApplicationScoped
public class AutoScalingStoredResourceArns implements StoredResourceArns {

    private static final String GROUP = "autoScalingGroup";
    private static final String LAUNCH_CONFIGURATION = "launchConfiguration";

    private final AutoScalingService autoScaling;

    @Inject
    public AutoScalingStoredResourceArns(AutoScalingService autoScaling) {
        this.autoScaling = autoScaling;
    }

    @Override
    public String namespace() {
        return "autoscaling";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1) {
            return Optional.empty();
        }
        return switch (type) {
            case GROUP -> Optional.ofNullable(autoScaling.findGroup(region, names.getFirst()))
                    .map(AutoScalingGroup::getAutoScalingGroupArn);
            case LAUNCH_CONFIGURATION -> autoScaling.findLaunchConfiguration(region, names.getFirst())
                    .map(LaunchConfiguration::getLaunchConfigurationArn);
            default -> Optional.empty();
        };
    }

    /**
     * The group an instance is in, and every group with a scaling policy of the name or ARN: a request naming a policy
     * by its name alone acts on each of them ({@link AutoScalingService#deletePolicy}).
     */
    @Override
    public List<String> through(String member, String value, String region) {
        return switch (member) {
            case "InstanceId" -> autoScaling.groupHoldingInstance(region, value)
                    .map(AutoScalingGroup::getAutoScalingGroupArn).stream().toList();
            case "PolicyName" -> autoScaling.groupsWithPolicy(region, value).stream()
                    .map(AutoScalingGroup::getAutoScalingGroupArn).toList();
            default -> List.of();
        };
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return group(arn).map(group -> StoredResourceArns.withEmptyValues(group.getTags())).orElse(Map.of());
    }

    private Optional<AutoScalingGroup> group(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "autoscaling", AutoScalingResourceType.AUTO_SCALING_GROUP.stem())) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String label = AutoScalingArnSegment.AUTO_SCALING_GROUP_NAME.prefix();
        int name = parsed.resource().indexOf(label);
        return name < 0 ? Optional.empty()
                : Optional.ofNullable(autoScaling.findGroup(parsed.region(), parsed.resource().substring(name + label.length())))
                        .filter(group -> arn.equals(group.getAutoScalingGroupArn()));
    }
}
