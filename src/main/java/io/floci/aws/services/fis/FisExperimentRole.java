package io.floci.aws.services.fis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decides, only under IAM enforcement, whether an experiment's role may inject the fault of one of its actions, with
 * the permission AWS's actions reference lists for the action
 * (https://docs.aws.amazon.com/fis/latest/userguide/fis-actions-reference.html) and the resource and condition keys
 * the Service Authorization Reference gives that permission.
 */
@ApplicationScoped
public class FisExperimentRole {

    private static final String PRINCIPAL = ServicePrincipals.of("fis");

    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleAssumptionAuthorizer roleAssumptions;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public FisExperimentRole(ServiceRoleAuthorizer serviceRoles, RoleAssumptionAuthorizer roleAssumptions,
                             RoleResourceAccessAuthorizer roleAccess) {
        this.serviceRoles = serviceRoles;
        this.roleAssumptions = roleAssumptions;
        this.roleAccess = roleAccess;
    }

    /**
     * Why the fault of {@code action} may not be injected into {@code targetArns}, or empty when it may. AWS FIS
     * assumes the role {@code experiment} names, which acts itself or, with {@code accountRoleArn}, the role that a
     * multi-account experiment has for the account of the targets, assumes that one
     * (https://docs.aws.amazon.com/fis/latest/userguide/multi-account-prerequisites.html).
     *
     * @param accountRoleArn null for none
     */
    Optional<String> refusal(JsonNode experiment, JsonNode action, Set<String> targetArns, String accountRoleArn) {
        if (!serviceRoles.enforces()) {
            return Optional.empty();
        }
        String experimentArn = JsonNodes.asText(experiment.path("arn"));
        String roleArn = JsonNodes.asText(experiment.path("roleArn"));
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(experimentArn);
        Permission permission = permission(experiment, action, targetArns);
        if (accountRoleArn == null) {
            return serviceRoles.refusal(roleArn, parsed.accountId(), PRINCIPAL, experimentArn, List.of(permission));
        }
        return serviceRoles.refusal(roleArn, parsed.accountId(), PRINCIPAL, experimentArn, List.of())
                .or(() -> roleAssumptions.refusal(roleArn, "sts:AssumeRole", accountRoleArn, parsed.region(),
                        Map.of("sts:ExternalId", List.of(experimentArn))))
                .or(() -> roleAccess.serviceCallRefusal(accountRoleArn, permission.action(),
                        permission.resourceArn(), parsed.region(), permission.requestKeys()));
    }

    private static Permission permission(JsonNode experiment, JsonNode action, Set<String> targetArns) {
        String actionId = JsonNodes.asText(action.path("actionId"));
        JsonNode parameters = action.path("parameters");
        List<String> percentage = List.of(String.valueOf(FisService.percentage(parameters)));
        if (FisStreamFault.ACTION_ID.equals(actionId)) {
            return new Permission("kinesis:InjectApiError", "*", null, Map.of(
                    "kinesis:FisActionId", List.of(actionId),
                    "kinesis:FisInjectPercentage", percentage,
                    "kinesis:FisTargetArns", List.copyOf(targetArns)));
        }
        String experimentArn = JsonNodes.asText(experiment.path("arn"));
        // The experiment is stored only once its first actions have started, so its tags are given here.
        Map<String, String> tags = new LinkedHashMap<>();
        experiment.path("tags").properties()
                .forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        return new Permission(FisApiFault.Kind.of(actionId).permission(), experimentArn, null,
                IamConditionContextResolver.withResourceTags(Map.of(
                        "fis:Service", List.of(JsonNodes.asText(parameters.path("service"))),
                        "fis:Operations", List.copyOf(FisService.operations(parameters)),
                        "fis:Percentage", percentage,
                        "fis:Targets", List.copyOf(targetArns)),
                        IamConditionContextResolver.resourceTagKeys(experimentArn, tags)));
    }
}
