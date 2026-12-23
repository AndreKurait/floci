package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Supplies an AMP workspace's resource policy, as PutResourcePolicy stored it, to IAM policy evaluation, for the
 * Prometheus-compatible APIs alone: "Only Prometheus-compatible APIs can be used for workspace sharing. You can add
 * non-Prometheus-compatible APIs to the policy, but they will be ignored" (AMP API Reference, PutResourcePolicy). Those
 * are the ones the guide's page of them lists, which the vendored resource policy requirements hold, so not
 * PreviewAnomalyDetector, which the data plane serves and that page does not list. A request for one of them that names
 * a workspace its own account does not hold is decided on the ARN of the one account in its Region that does, so that
 * account's policy can grant it; every other request, the control plane's among them, is decided on its own
 * account's ARN, where another account's workspace is never found.
 */
@ApplicationScoped
public class ApsResourcePolicyProvider implements ResourcePolicyProvider {

    private static final String SERVICE = "aps";

    private final ApsService workspaces;
    private final ObjectMapper objectMapper;
    /** The action of each API the data plane serves: {@code aps:RemoteWrite} and the rest. */
    private final Set<String> dataPlaneActions;

    @Inject
    public ApsResourcePolicyProvider(ApsService workspaces, ObjectMapper objectMapper) {
        this(workspaces, objectMapper, ApsPrometheusApis.table());
    }

    ApsResourcePolicyProvider(ApsService workspaces, ObjectMapper objectMapper, ApsPrometheusApis apis) {
        this.workspaces = workspaces;
        this.objectMapper = objectMapper;
        this.dataPlaneActions = apis.routes().stream()
                .map(route -> SERVICE + ":" + route.api())
                .collect(Collectors.toUnmodifiableSet());
    }

    /** No action, so no API a workspace is shared for: none. */
    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return List.of();
    }

    /** The workspace's policy, owned by the account its ARN names, for an action it can be shared for; none otherwise. */
    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String action, String resourceArn) {
        if (workspaceSharedFor(action, resourceArn).isEmpty()) {
            return List.of();
        }
        return ResourcePolicyProvider.attached(objectMapper, resourceArn,
                workspaces.resourcePolicyOf(resourceArn).orElse(null));
    }

    /**
     * For an action a workspace can be shared for, the ARN of the workspace in the one account of its Region that holds
     * it when the request's own account does not ({@link ApsService#sharedWorkspaceHolder}); the ARN as built otherwise.
     */
    @Override
    public String resolveResourceArn(String credentialScope, String action, String resourceArn) {
        if (!SERVICE.equals(credentialScope)) {
            return resourceArn;
        }
        Optional<String> workspaceId = workspaceSharedFor(action, resourceArn);
        if (workspaceId.isEmpty()) {
            return resourceArn;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        return workspaces.sharedWorkspaceHolder(arn.accountId(), arn.region(), workspaceId.get())
                .map(holder -> new AwsArnUtils.Arn(arn.partition(), arn.service(), arn.region(), holder,
                        arn.resource()).toString())
                .orElse(resourceArn);
    }

    /**
     * The id of the one workspace {@code resourceArn} names when a workspace can be shared for {@code action}; none for
     * any other action, for another resource and for an ARN with the id open, which names no one workspace.
     */
    private Optional<String> workspaceSharedFor(String action, String resourceArn) {
        if (!dataPlaneActions.contains(action)) {
            return Optional.empty();
        }
        Optional<String> workspaceId = ResourcePolicyProvider.regionalArn(resourceArn, SERVICE)
                .flatMap(arn -> ApsService.workspaceIdOf(arn.resource()))
                .filter(id -> !id.contains("/") && !id.contains("*") && !id.contains("?"));
        return workspaceId.isPresent() && !ResourcePolicyRequirements.givenByNoPolicy(action, resourceArn)
                ? workspaceId : Optional.empty();
    }
}
