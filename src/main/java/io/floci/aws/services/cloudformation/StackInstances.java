package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Tag;

import java.util.Collection;
import java.util.Map;

/**
 * Which EC2 instances belong to a stack, as an instance that calls CloudFormation without credentials may only name
 * "the stack that the instance belongs to"
 * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cfn-helper-scripts-reference.html">CloudFormation
 * helper scripts</a>). AWS does not say what makes it belong. Here it is a resource of the stack itself, or an instance
 * of an Auto Scaling group that is one: in AWS's AutoScalingMultiAZWithNotifications sample those call without credentials.
 * A stack nested in it, or the one it is nested in, is another stack.
 */
final class StackInstances {

    private static final String INSTANCE = "AWS::EC2::Instance";
    private static final String GROUP = "AWS::AutoScaling::AutoScalingGroup";

    private StackInstances() {
    }

    /** Whether {@code instance}, which is in the Auto Scaling groups {@code groups}, belongs to {@code stack}. */
    static boolean holds(Stack stack, Instance instance, Collection<String> groups) {
        if ("DELETE_COMPLETE".equals(stack.getStatus())) {
            return false;
        }
        Map<String, StackResource> resources = stack.resourcesSnapshot();
        return resources.values().stream().anyMatch(resource -> resource.getPhysicalId() != null
                && (INSTANCE.equals(resource.getResourceType())
                        && resource.getPhysicalId().equals(instance.getInstanceId())
                || GROUP.equals(resource.getResourceType()) && groups.contains(resource.getPhysicalId())))
                || isBeingMade(stack, resources, instance);
    }

    /**
     * Whether the stack's running operation launched the instance. Its user data runs while the resource is still
     * being made, which has no physical ID before it is done, or has the one of what it replaces. Until then the tags
     * tell that nobody but CloudFormation can give ({@link SystemTags}). An instance keeps
     * them when it leaves the stack, so one from before the operation does not count.
     */
    private static boolean isBeingMade(Stack stack, Map<String, StackResource> resources, Instance instance) {
        String logicalId = tag(instance, "aws:cloudformation:logical-id");
        if (logicalId == null || instance.getLaunchTime() == null
                || !stack.getStackId().equals(tag(instance, "aws:cloudformation:stack-id"))) {
            return false;
        }
        StackResource resource = resources.get(logicalId);
        return resource != null
                && (INSTANCE.equals(resource.getResourceType()) || GROUP.equals(resource.getResourceType()))
                && stack.getOperations().stream().anyMatch(operation -> operation.running()
                        && !instance.getLaunchTime().isBefore(operation.getStartTime()));
    }

    private static String tag(Instance instance, String key) {
        return instance.getTags().stream().filter(tag -> key.equals(tag.getKey())).map(Tag::getValue)
                .findFirst().orElse(null);
    }
}
