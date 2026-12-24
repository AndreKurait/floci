package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Cognito::LogDeliveryConfiguration}, where a user pool sends its logs. {@code Ref} and
 * {@code Id} are the pool's ID. A pool has one configuration, which this replaces; deleting it leaves the pool none.
 */
@ApplicationScoped
public class CognitoLogDeliveryCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Cognito::LogDeliveryConfiguration";
    private static final TypeReference<List<Map<String, Object>>> CONFIGURATIONS = new TypeReference<>() {};

    private final CognitoService cognito;

    @Inject
    public CognitoLogDeliveryCfnProvisioner(CognitoService cognito) {
        this.cognito = cognito;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean writesOverExisting(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        String pool = text(values, "UserPoolId");
        List<Map<String, Object>> configurations = values.hasNonNull("LogConfigurations")
                ? MAPPER.convertValue(values.get("LogConfigurations"), CONFIGURATIONS) : List.of();
        Runnable write = () -> cognito.setLogDeliveryConfiguration(pool, configurations);
        if (creates) {
            r.setPhysicalId(pool);
            takeOver(r, null, Map.of(), ctx, write);
        } else {
            change(r, null, Map.of(), ctx, write);
        }
        r.getAttributes().put("Id", pool);
        settle(r, Map.of(), digest);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return cognito.getLogDeliveryConfiguration(physicalId).getLogConfigurations();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        cognito.setLogDeliveryConfiguration(physicalId, MAPPER.convertValue(held, CONFIGURATIONS));
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("A log delivery configuration has no tags");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException("A log delivery configuration has no tags");
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId,
                () -> cognito.setLogDeliveryConfiguration(physicalId, List.of()), "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
