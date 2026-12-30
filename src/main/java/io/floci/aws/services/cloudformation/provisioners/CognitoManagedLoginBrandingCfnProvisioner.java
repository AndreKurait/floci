package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.ManagedLoginBranding;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code AWS::Cognito::ManagedLoginBranding}, the look of an app client's managed login pages. Its source and assets
 * change in place; another client replaces it.
 */
@ApplicationScoped
public class CognitoManagedLoginBrandingCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::Cognito::ManagedLoginBranding";
    private static final String SNAPSHOT = CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CognitoService cognito;

    @Inject
    public CognitoManagedLoginBrandingCfnProvisioner(CognitoService cognito) {
        this.cognito = cognito;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, List.of("ManagedLoginBrandingId"));
        String pool = given.path("UserPoolId").stringValue();
        Boolean cognitoValues = given.path("UseCognitoProvidedValues").booleanValue(false);
        Map<String, Object> settings = given.has("Settings")
                ? MAPPER.convertValue(given.get("Settings"), new TypeReference<>() { }) : null;
        List<Map<String, Object>> assets = given.has("Assets")
                ? MAPPER.convertValue(given.get("Assets"), new TypeReference<>() { }) : null;
        ManagedLoginBranding branding;
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            String id = brandingId(ctx.priorPhysicalId());
            String before = MAPPER.writeValueAsString(cognito.describeManagedLoginBranding(pool, id));
            branding = cognito.updateManagedLoginBranding(pool, id, cognitoValues, settings, assets);
            r.getAttributes().put(SNAPSHOT, before);
        } else {
            branding = cognito.createManagedLoginBranding(pool, given.path("ClientId").stringValue(""), cognitoValues,
                    settings, assets);
        }
        r.setPhysicalId(pool + "|" + branding.getManagedLoginBrandingId());
        r.getAttributes().put("ManagedLoginBrandingId", branding.getManagedLoginBrandingId());
    }

    private static String brandingId(String physicalId) {
        return physicalId.substring(physicalId.indexOf('|') + 1);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!physicalId.contains("|")) {
            return;
        }
        CfnDeletes.safeDelete("Cognito managed login branding", physicalId, () -> cognito.deleteManagedLoginBranding(
                physicalId.substring(0, physicalId.indexOf('|')), brandingId(physicalId)), "ResourceNotFoundException");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        cognito.restoreManagedLoginBranding(MAPPER.convertValue(snapshot, ManagedLoginBranding.class));
    }
}
