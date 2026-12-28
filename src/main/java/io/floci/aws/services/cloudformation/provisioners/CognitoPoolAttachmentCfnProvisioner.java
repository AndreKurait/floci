package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.CognitoUiCustomizations;
import io.floci.aws.services.cognito.model.RiskConfiguration;
import io.floci.aws.services.cognito.model.UiCustomization;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions the risk configuration and the classic hosted UI's branding of an app client or, with the {@code ClientId}
 * {@code ALL}, of the user pool. {@code Ref} is the type's name, the user pool's id and the client's, joined by dashes.
 */
@ApplicationScoped
public class CognitoPoolAttachmentCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String RISK = "AWS::Cognito::UserPoolRiskConfigurationAttachment";
    private static final String BRANDING = "AWS::Cognito::UserPoolUICustomizationAttachment";
    private static final String ALL_CLIENTS = CognitoUiCustomizations.ALL_CLIENTS;

    private final CognitoService cognito;

    /** What an attachment is for. */
    private record Target(String pool, String client) {

        /** The client as the risk configuration's API names it: without one, the user pool. */
        String riskClient() {
            return ALL_CLIENTS.equals(client) ? null : client;
        }
    }

    @Inject
    public CognitoPoolAttachmentCfnProvisioner(CognitoService cognito) {
        this.cognito = cognito;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(RISK, BRANDING);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String type = r.getResourceType();
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Target target = new Target(text(values, "UserPoolId"), text(values, "ClientId"));
        ObjectNode request;
        Runnable write;
        switch (r.getResourceType()) {
            case RISK -> {
                request = take(values, "AccountTakeoverRiskConfiguration", "CompromisedCredentialsRiskConfiguration",
                        "RiskExceptionConfiguration");
                request.put("UserPoolId", target.pool());
                if (target.riskClient() != null) {
                    request.put("ClientId", target.client());
                }
                write = () -> cognito.riskConfigurations().set(request);
            }
            case BRANDING -> {
                request = take(values, "CSS");
                request.put("UserPoolId", target.pool()).put("ClientId", target.client());
                write = () -> cognito.uiCustomizations().set(request);
            }
            default -> throw new IllegalStateException("Unexpected type " + type);
        }
        if (creates) {
            String id = prefix(type) + target.pool() + "-" + target.client();
            if (isAttached(type, target)) {
                throw CfnExceptions.alreadyExists(type, id);
            }
            write.run();
            r.setPhysicalId(id);
        } else {
            change(r, null, Map.of(), ctx, write);
        }
        settle(r, Map.of(), digest);
    }

    private static String prefix(String type) {
        return type.substring(type.lastIndexOf(':') + 1) + "-";
    }

    /**
     * What the attachment {@code physicalId} is for. An id that {@code floci:override-id} chose may hold dashes, so the
     * one between the user pool and the client is the one with a client of a user pool around it.
     */
    private Target target(String type, String physicalId) {
        String ids = physicalId.substring(prefix(type).length());
        for (int dash = ids.lastIndexOf('-'); dash > 0; dash = ids.lastIndexOf('-', dash - 1)) {
            Target target = new Target(ids.substring(0, dash), ids.substring(dash + 1));
            if (cognito.hasUserPoolClient(target.pool(), target.riskClient())) {
                return target;
            }
        }
        throw new AwsException("ResourceNotFoundException", "No user pool and app client for " + physicalId, 400);
    }

    /** Whether the target has what the attachment gives it. A branding set to neither CSS nor logo is none. */
    private boolean isAttached(String type, Target target) {
        return RISK.equals(type) ? risk(target).isPresent() : branding(target).filter(UiCustomization::brands).isPresent();
    }

    private Optional<RiskConfiguration> risk(Target target) {
        return cognito.riskConfigurations().find(target.pool(), target.riskClient());
    }

    private Optional<UiCustomization> branding(Target target) {
        return cognito.uiCustomizations().find(target.pool(), target.client());
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        Target target = target(resourceType, physicalId);
        return RISK.equals(resourceType) ? risk(target).orElse(null) : branding(target).orElse(null);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        Target target = target(resourceType, physicalId);
        if (RISK.equals(resourceType)) {
            cognito.riskConfigurations().put(target.pool(), target.riskClient(),
                    held.isObject() ? MAPPER.convertValue(held, RiskConfiguration.class) : null);
        } else {
            cognito.uiCustomizations().put(target.pool(), target.client(),
                    held.isObject() ? MAPPER.convertValue(held, UiCustomization.class) : null);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId,
                () -> restore(resourceType, physicalId, MAPPER.nullNode(), region), "ResourceNotFoundException");
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("An attachment has no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("An attachment has no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
