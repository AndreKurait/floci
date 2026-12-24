package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides, with IAM enforcement on, whether what runs on a cluster may have a session of its role, as AWS has each
 * assumed. The role of the cluster's EC2 instance profile is one EC2 assumes for the cluster's instances, so it has to
 * trust {@code ec2.amazonaws.com}. A runtime role is one that role assumes: "Amazon EMR clusters use the Amazon EC2
 * instance profile role to assume the runtime roles", so its trust policy has to admit the instance profile's role,
 * whose own policies are read as for any role that assumes another
 * (https://docs.aws.amazon.com/emr/latest/ManagementGuide/emr-steps-runtime-roles.html). No source gives what EMR
 * answers for a role it cannot use, so the reasons are those of the shared checks. The cluster's {@code ServiceRole},
 * which trusts {@code elasticmapreduce.amazonaws.com}, is not asked: nothing in Floci acts as it.
 */
@ApplicationScoped
public class EmrRoleTrust {

    private static final String EC2 = ServicePrincipals.of("ec2");
    private static final String ASSUME_ROLE = "sts:AssumeRole";

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleAssumptionAuthorizer roleAssumptions;

    @Inject
    public EmrRoleTrust(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                        RoleAssumptionAuthorizer roleAssumptions) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAssumptions = roleAssumptions;
    }

    /**
     * Refuses {@code role}, which a step, command or session on a cluster runs as, where the cluster may not have it:
     * {@code instanceRole}, the role of its instance profile, or a runtime role that role assumes. A cluster with no
     * instance profile has no role to assume a runtime role with; what runs on it as no role gets no session.
     *
     * @throws IllegalArgumentException saying why, before a session is made
     */
    public void requireAssumable(String role, String instanceRole, String accountId, String region) {
        if (role == null || !config.services().iam().enforcementEnabled()) {
            return;
        }
        if (instanceRole == null) {
            throw new IllegalArgumentException("The cluster has no EC2 instance profile whose role could assume "
                    + role + ".");
        }
        requireInstanceRole(instanceRole, accountId, region);
        if (!role.equals(instanceRole)) {
            refuse(roleAssumptions.refusal(instanceRole, ASSUME_ROLE, role, region, Map.of()));
        }
    }

    /**
     * Refuses {@code role}, the role of a cluster's EC2 instance profile, null for none, where EC2 may not assume it
     * for the cluster's primary node, whose ARN is the request's {@code aws:SourceArn}, as it is for the credentials
     * the node's instance metadata hands out.
     *
     * @throws IllegalArgumentException saying why, before a session is made
     */
    public void requireInstanceRole(String role, String accountId, String region) {
        if (role == null || !config.services().iam().enforcementEnabled()) {
            return;
        }
        if (!AwsArnUtils.isArn(role)) {
            // The name of a profile IAM holds no role for (EmrService.instanceProfileRole).
            throw new IllegalArgumentException("The role " + role + " does not exist.");
        }
        ServiceRole assumed = instanceRole(role, accountId, region);
        refuse(serviceRoles.refusal(assumed.arn(), assumed.accountId(), assumed.servicePrincipal(),
                assumed.sourceArn(), List.of()));
    }

    /** The role of a cluster's EC2 instance profile as EC2 assumes it for the cluster's primary node. */
    static ServiceRole instanceRole(String role, String accountId, String region) {
        return new ServiceRole(role, accountId, EC2, AwsArnUtils.Arn.of("ec2", region, accountId,
                Ec2ResourceType.INSTANCE.prefix() + EmrService.ec2InstanceId(1)).toString());
    }

    private static void refuse(Optional<String> refusal) {
        if (refusal.isPresent()) {
            throw new IllegalArgumentException(refusal.get());
        }
    }
}
