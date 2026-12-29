package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Whether Auto Scaling may publish to a topic. It publishes as the group's service-linked role, whose policy allows
 * {@code sns:Publish}, so a topic of another account needs a policy that lets that role in. Everything is allowed
 * while IAM enforcement is off.
 */
@ApplicationScoped
public class AutoScalingTopicAccess {

    private static final String PRINCIPAL = ServicePrincipals.of("autoscaling");

    private final EmulatorConfig config;
    private final IamService iam;
    private final ServiceRoleAuthorizer serviceRoles;
    private final SnsKeyAuthorizer topicKeys;

    @Inject
    public AutoScalingTopicAccess(EmulatorConfig config, IamService iam, ServiceRoleAuthorizer serviceRoles,
                                  SnsKeyAuthorizer topicKeys) {
        this.config = config;
        this.iam = iam;
        this.serviceRoles = serviceRoles;
        this.topicKeys = topicKeys;
    }

    /** Whether the group's role is one of its account that trusts Auto Scaling for the group and may publish. */
    boolean mayPublish(AutoScalingGroup group, String topicArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        String groupArn = group.getAutoScalingGroupArn();
        return serviceRoles.refusal(roleOf(group), AwsArnUtils.parse(groupArn).accountId(), PRINCIPAL, groupArn,
                List.of(new Permission("sns:Publish", topicArn))).isEmpty();
    }

    /** Whether the key the topic is encrypted with, where it is, lets the group's role in. */
    boolean mayUseKey(AutoScalingGroup group, String topicArn) {
        return !config.services().iam().enforcementEnabled()
                || topicKeys.roleProducerRefusal(roleOf(group), topicArn).isEmpty();
    }

    /**
     * The group's service-linked role, or, when it names none or the account's default one, that one, which Auto
     * Scaling creates when it is missing.
     */
    private String roleOf(AutoScalingGroup group) {
        String role = group.getServiceLinkedRoleArn();
        boolean standard = role == null || role.isBlank() || ServiceLinkedRoles.roleName(PRINCIPAL)
                .filter(name -> role.endsWith("/" + name)).isPresent();
        if (!standard) {
            return role;
        }
        return RequestScopes.callAsService(AwsArnUtils.parse(group.getAutoScalingGroupArn()).accountId(),
                group.getRegion(), () -> iam.ensureServiceLinkedRole(PRINCIPAL, null, null).getArn());
    }
}
