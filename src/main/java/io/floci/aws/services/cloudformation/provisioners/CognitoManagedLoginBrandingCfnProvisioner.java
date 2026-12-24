package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.ManagedLoginBranding;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the branding of an app client's managed login pages. {@code Ref} is its id, without the user pool. */
@ApplicationScoped
public class CognitoManagedLoginBrandingCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String BRANDING = "AWS::Cognito::ManagedLoginBranding";

    private final CognitoService cognito;

    @Inject
    public CognitoManagedLoginBrandingCfnProvisioner(CognitoService cognito) {
        this.cognito = cognito;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BRANDING);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(BRANDING, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        String pool = text(values, "UserPoolId");
        // The API's own refusal of a client it does not find answers a template without one, too.
        String client = JsonNodes.asText(values.path("ClientId"));
        Boolean cognitoValues = flag(values, "UseCognitoProvidedValues");
        Map<String, Object> settings = values.hasNonNull("Settings")
                ? MAPPER.convertValue(values.get("Settings"), new TypeReference<Map<String, Object>>() { }) : null;
        List<Map<String, Object>> assets = values.hasNonNull("Assets")
                ? MAPPER.convertValue(values.get("Assets"), new TypeReference<List<Map<String, Object>>>() { }) : null;
        if (creates) {
            create(BRANDING, client, "ManagedLoginBrandingExistsException", () -> r.setPhysicalId(
                    cognito.createManagedLoginBranding(pool, client, cognitoValues, settings, assets)
                            .getManagedLoginBrandingId()));
        } else {
            change(r, null, Map.of(), ctx, () -> cognito.updateManagedLoginBranding(pool, r.getPhysicalId(),
                    cognitoValues, settings, assets));
        }
        r.getAttributes().put("ManagedLoginBrandingId", r.getPhysicalId());
        settle(r, Map.of(), digest);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> cognito.deleteManagedLoginBranding(
                cognito.managedLoginBranding(physicalId).getUserPoolId(), physicalId), "ResourceNotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return cognito.managedLoginBranding(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        cognito.restoreManagedLoginBranding(MAPPER.convertValue(held, ManagedLoginBranding.class));
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("A branding has no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("A branding has no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
