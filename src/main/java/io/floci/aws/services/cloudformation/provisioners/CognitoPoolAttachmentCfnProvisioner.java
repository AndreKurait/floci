package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.RiskConfiguration;
import io.floci.aws.services.cognito.model.UiCustomization;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The settings of a Cognito user pool that are resources of their own in a template: its log delivery, and the risk
 * configuration and the classic hosted UI's branding, which one app client may also have. A pool or client has one of
 * each. An update sets the whole, and deleting the resource takes the setting away.
 */
@ApplicationScoped
public class CognitoPoolAttachmentCfnProvisioner implements CfnSnapshotUndo {

    private static final String RISK = "AWS::Cognito::UserPoolRiskConfigurationAttachment";
    private static final String BRANDING = "AWS::Cognito::UserPoolUICustomizationAttachment";
    private static final String LOGS = "AWS::Cognito::LogDeliveryConfiguration";
    private static final String SNAPSHOT = CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<List<Map<String, Object>>> LOG_CONFIGURATIONS = new TypeReference<>() { };

    private final CognitoService cognito;

    @Inject
    public CognitoPoolAttachmentCfnProvisioner(CognitoService cognito) {
        this.cognito = cognito;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(RISK, BRANDING, LOGS);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String type = r.getResourceType();
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        if (LOGS.equals(type)) {
            CfnExceptions.refuseReadOnly(given, List.of("Id"));
        }
        Target target = new Target(given.path("UserPoolId").stringValue(), given.path("ClientId").stringValue(null));
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean inPlace = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement();
        Optional<?> held = held(type, target);
        if (!inPlace && held.isPresent()) {
            throw CfnExceptions.alreadyExists(type, target.physicalId());
        }
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.set("held", MAPPER.valueToTree(held.orElse(null)));
        switch (type) {
            case RISK -> cognito.riskConfigurations().set(given);
            case BRANDING -> cognito.uiCustomizations().set(given);
            case LOGS -> {
                cognito.setLogDeliveryConfiguration(target.pool(), logConfigurations(given.path("LogConfigurations")));
                r.getAttributes().put("Id", target.pool());
            }
            default -> throw new IllegalStateException("Unexpected type " + type);
        }
        if (inPlace) {
            r.getAttributes().put(SNAPSHOT, snapshot.toString());
        }
        r.setPhysicalId(target.physicalId());
    }

    private static List<Map<String, Object>> logConfigurations(JsonNode configurations) {
        return configurations.isArray() ? MAPPER.convertValue(configurations, LOG_CONFIGURATIONS) : List.of();
    }

    /** What the pool or client itself has. */
    private Optional<?> held(String type, Target target) {
        return switch (type) {
            case RISK -> cognito.riskConfigurations().find(target.pool(), target.client());
            case BRANDING -> cognito.uiCustomizations().find(target.pool(), target.client())
                    .filter(UiCustomization::brands);
            default -> Optional.of(cognito.getLogDeliveryConfiguration(target.pool()).getLogConfigurations())
                    .filter(configurations -> !configurations.isEmpty());
        };
    }

    /** Gives {@code target} what {@link #held} answered, null for nothing. */
    private void put(String type, Target target, JsonNode held) {
        boolean none = held == null || held.isNull();
        switch (type) {
            case RISK -> cognito.riskConfigurations().put(target.pool(), target.client(),
                    none ? null : MAPPER.convertValue(held, RiskConfiguration.class));
            case BRANDING -> cognito.uiCustomizations().put(target.pool(), target.client(),
                    none ? null : MAPPER.convertValue(held, UiCustomization.class));
            default -> cognito.setLogDeliveryConfiguration(target.pool(),
                    none ? List.of() : logConfigurations(held));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> put(resourceType, Target.of(physicalId), null),
                "ResourceNotFoundException");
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
        put(resource.getResourceType(), Target.of(resource.getPhysicalId()), snapshot.get("held"));
    }

    /** The user pool and, where the type has one, the app client or {@code ALL}. Neither holds a {@code |}. */
    private record Target(String pool, String client) {

        static Target of(String physicalId) {
            String[] parts = physicalId.split("\\|", 2);
            return new Target(parts[0], parts.length == 1 ? null : parts[1]);
        }

        String physicalId() {
            return client == null ? pool : pool + "|" + client;
        }
    }
}
