package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Supplies an AMP workspace's resource policy to IAM policy evaluation, for the Prometheus-compatible APIs alone: "Only
 * Prometheus-compatible APIs can be used for workspace sharing. You can add non-Prometheus-compatible APIs to the
 * policy, but they will be ignored" (AMP API Reference, PutResourcePolicy). A request for one of those APIs that names
 * a workspace its own account does not hold is decided on the ARN of the one account in its Region that does, so that
 * account's policy can grant it; every other request, the control plane's among them, is decided on its own
 * account's ARN, where another account's workspace is never found.
 */
@ApplicationScoped
public class ApsResourcePolicyProvider implements ResourcePolicyProvider {

    private static final String SERVICE = "aps";
    private static final String WORKSPACE = ApsResourceType.WORKSPACE.prefix();

    private final ApsService service;
    private final ObjectMapper objectMapper;
    /** The actions a workspace can be shared for: each Prometheus-compatible API's, {@code aps:RemoteWrite} and the rest. */
    private final Set<String> sharedActions;

    @Inject
    public ApsResourcePolicyProvider(ApsService service, ObjectMapper objectMapper) {
        this(service, objectMapper, ApsPrometheusApis.table());
    }

    ApsResourcePolicyProvider(ApsService service, ObjectMapper objectMapper, ApsPrometheusApis apis) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.sharedActions = apis.routes().stream()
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
        if (!sharedActions.contains(action)) {
            return List.of();
        }
        Optional<String> workspaceId = workspaceId(resourceArn);
        if (workspaceId.isEmpty()) {
            return List.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        return ResourcePolicyProvider.attached(objectMapper, resourceArn,
                service.policyOfWorkspace(arn.accountId(), arn.region(), workspaceId.get()).orElse(null));
    }

    /**
     * For an action a workspace can be shared for, the ARN of the workspace in the one account of its Region that holds
     * it when the request's own account does not ({@link ApsService#sharedWorkspaceHolder}); the ARN as built otherwise.
     */
    @Override
    public String resolveResourceArn(String credentialScope, String action, String resourceArn) {
        if (!SERVICE.equals(credentialScope) || !sharedActions.contains(action)) {
            return resourceArn;
        }
        Optional<String> workspaceId = workspaceId(resourceArn);
        if (workspaceId.isEmpty()) {
            return resourceArn;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        return service.sharedWorkspaceHolder(arn.accountId(), arn.region(), workspaceId.get())
                .map(holder -> new AwsArnUtils.Arn(arn.partition(), arn.service(), arn.region(), holder,
                        arn.resource()).toString())
                .orElse(resourceArn);
    }

    /** The id of the one workspace {@code resourceArn} names, none for another resource or a pattern. */
    private static Optional<String> workspaceId(String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, SERVICE);
        if (parsed.isEmpty() || !parsed.get().resource().startsWith(WORKSPACE)) {
            return Optional.empty();
        }
        String id = parsed.get().resource().substring(WORKSPACE.length());
        if (id.isEmpty() || id.contains("/") || id.contains("*") || id.contains("?")) {
            return Optional.empty();
        }
        return Optional.of(id);
    }
}
