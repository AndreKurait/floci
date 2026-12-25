package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyJsonHandler;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyService;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyAlias;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::PaymentCryptography::Key}, whose physical ID is the key's ARN, and
 * {@code AWS::PaymentCryptography::Alias}, whose is its name.
 */
@ApplicationScoped
public class PaymentCryptographyCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String KEY = "AWS::PaymentCryptography::Key";
    private static final String ALIAS = "AWS::PaymentCryptography::Alias";
    private static final String REGIONS = "ReplicationRegions";
    private static final String DELETE_POLICY = "payment-cryptography:DeleteResourcePolicy";
    /** "This data is immutable after the key is created", say their descriptions of the key's values. */
    private static final List<String> IMMUTABLE = List.of("KeyAttributes", "Exportable", "DeriveKeyUsage",
            "KeyCheckValueAlgorithm");

    private final PaymentCryptographyJsonHandler api;
    private final PaymentCryptographyService keys;

    @Inject
    public PaymentCryptographyCfnProvisioner(PaymentCryptographyJsonHandler api, PaymentCryptographyService keys) {
        this.api = api;
        this.keys = keys;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(KEY, ALIAS);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = Map.of();
        switch (r.getResourceType()) {
            case KEY -> {
                tags = ctx.resolveTags(props, "Tags");
                if (creates) {
                    createKey(r, values, tags, ctx);
                } else {
                    updateKey(r, props, values, tags, ctx);
                }
                PaymentCryptographyKey key = key(r.getPhysicalId(), ctx.region());
                r.getAttributes().put("KeyIdentifier", key.getArn());
                r.getAttributes().put("KeyOrigin", key.getKeyOrigin());
                r.getAttributes().put("KeyState", key.getKeyState());
            }
            case ALIAS -> alias(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void createKey(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        ObjectNode request = take(values, "KeyAttributes", "Exportable", "DeriveKeyUsage", "KeyCheckValueAlgorithm",
                "Enabled", "ReplicationRegions");
        tags.forEach((key, value) -> request.withArray("Tags").addObject().put("Key", key).put("Value", value));
        ctx.requireCall(r, "payment-cryptography:CreateKey", request);
        JsonNode made = MAPPER.valueToTree(api.handle("CreateKey", request, ctx.region()).getEntity());
        r.setPhysicalId(text(made.path("Key"), "KeyArn"));
        String policy = text(values, "Policy");
        if (policy != null) {
            attach(r.getPhysicalId(), policy, ctx.region());
        }
    }

    private void attach(String arn, String policy, String region) {
        api.handle("PutResourcePolicy", MAPPER.createObjectNode().put("ResourceArn", arn).put("Policy", policy),
                region);
    }

    private void updateKey(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                           ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes(KEY, props);
        for (String name : IMMUTABLE) {
            PropertyChanges.Kind kind = changes.kindOf(name);
            if (kind == PropertyChanges.Kind.ADDED || kind == PropertyChanges.Kind.CHANGED) {
                throw new AwsException("ValidationException", name + " is immutable after the key is created.", 400);
            }
        }
        String region = ctx.region();
        String arn = r.getPhysicalId();
        // What the update does not change stays as it is on the key.
        JsonNode written = ctx.written(KEY, props, values);
        String policy = text(written, "Policy");
        PaymentCryptographyKey found = key(arn, region);
        boolean dropsPolicy = text(values, "Policy") == null && ctx.previouslyDeclared("Policy")
                && found.getResourcePolicy() != null;
        Boolean enabled = flag(written, "Enabled");
        boolean starts = Boolean.TRUE.equals(enabled) && !found.isEnabled();
        boolean stops = Boolean.FALSE.equals(enabled) && found.isEnabled();
        List<String> now = List.copyOf(found.getReplicationRegions());
        List<String> wanted = texts(written, REGIONS);
        List<String> before = texts(CfnPropertyTypes.readValidated(KEY, ctx.priorProperties(), ctx.priorEngine()),
                REGIONS);
        // Only what the template said before is taken away: the others are those the account replicates to by default.
        List<String> dropped = wanted == null || before == null ? List.of()
                : before.stream().filter(target -> now.contains(target) && !wanted.contains(target)).toList();
        List<String> added = wanted == null ? List.of()
                : wanted.stream().filter(target -> !now.contains(target)).toList();
        ObjectNode named = MAPPER.createObjectNode().put("ResourceArn", arn);
        if (dropsPolicy) {
            ctx.requireUpdateCall(r, DELETE_POLICY, named);
            ctx.undoneBy(r, "payment-cryptography:PutResourcePolicy",
                    named.deepCopy().put("Policy", found.getResourcePolicy()));
        } else if (policy != null && found.getResourcePolicy() == null) {
            ctx.undoneBy(r, DELETE_POLICY, named);
        }
        require(r, "StartKeyUsage", "StopKeyUsage", starts, List.of(), ctx);
        require(r, "StopKeyUsage", "StartKeyUsage", stops, List.of(), ctx);
        require(r, "RemoveKeyReplicationRegions", "AddKeyReplicationRegions", !dropped.isEmpty(), dropped, ctx);
        require(r, "AddKeyReplicationRegions", "RemoveKeyReplicationRegions", !added.isEmpty(), added, ctx);
        change(r, arn, tags, ctx, () -> {
            if (policy != null) {
                attach(arn, policy, region);
            } else if (dropsPolicy) {
                keys.deleteResourcePolicy(key(arn, region));
            }
            // A key takes another Region only while it is in use, so it is started first and stopped last.
            if (starts) {
                keys.startKeyUsage(key(arn, region));
            }
            if (!dropped.isEmpty()) {
                keys.removeKeyReplicationRegions(region, arn, dropped);
            }
            if (!added.isEmpty()) {
                keys.addKeyReplicationRegions(region, arn, added);
            }
            if (stops) {
                keys.stopKeyUsage(key(arn, region));
            }
        });
    }

    /**
     * Each step of an update is a request of its own, and the right to make one is no right to make another, as the
     * one the rollback {@code undoes} it with.
     */
    private static void require(StackResource r, String operation, String undoes, boolean made, List<String> regions,
                                ProvisionContext ctx) {
        if (made) {
            ObjectNode request = MAPPER.createObjectNode().put("KeyIdentifier", r.getPhysicalId());
            if (!regions.isEmpty()) {
                regions.forEach(request.putArray(REGIONS)::add);
            }
            ctx.requireUpdateCall(r, "payment-cryptography:" + operation, request);
            ctx.undoneBy(r, "payment-cryptography:" + undoes, request);
        }
    }

    private void alias(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String name = text(values, "AliasName");
        ObjectNode request = take(values, "AliasName", "KeyArn");
        if (creates) {
            create(ALIAS, name, "ConflictException", () -> api.handle("CreateAlias", request, ctx.region()));
            r.setPhysicalId(name);
        } else {
            // Without a key the alias is detached from the one it has.
            change(r, null, Map.of(), ctx, () -> api.handle("UpdateAlias", request, ctx.region()));
        }
    }

    private PaymentCryptographyKey key(String arn, String region) {
        PaymentCryptographyKey key = keys.findKey(region, arn);
        if (key == null) {
            throw new AwsException("ResourceNotFoundException", "Key " + arn + " is not found", 400);
        }
        return key;
    }

    /** The settings an update may change; the key's material stays with the service. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        if (ALIAS.equals(resourceType)) {
            PaymentCryptographyAlias alias = keys.findAlias(region, physicalId);
            return held.put("key", alias == null ? null : alias.getKeyArn());
        }
        PaymentCryptographyKey key = key(physicalId, region);
        held.put("policy", key.getResourcePolicy()).put("enabled", key.isEnabled())
                .put("defaults", key.isUsingDefaultReplicationRegions());
        key.getReplicationRegions().forEach(held.putArray("regions")::add);
        return held;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (ALIAS.equals(resourceType)) {
            PaymentCryptographyKey key = keys.findKey(region, text(held, "key"));
            if (key == null) {
                keys.detachAlias(region, physicalId);
            } else {
                keys.updateAlias(physicalId, key);
            }
            return;
        }
        boolean enabled = held.path("enabled").asBoolean();
        if (!enabled) {
            keys.stopKeyUsage(key(physicalId, region));
        }
        String policy = text(held, "policy");
        if (policy != null) {
            keys.putResourcePolicy(key(physicalId, region), policy);
        } else if (key(physicalId, region).getResourcePolicy() != null) {
            keys.deleteResourcePolicy(key(physicalId, region));
        }
        keys.restoreReplicationRegions(region, physicalId, texts(held, "regions"),
                held.path("defaults").asBoolean());
        if (enabled) {
            keys.startKeyUsage(key(physicalId, region));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return keys.listTags(key(arn, region));
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        keys.tag(key(arn, region), tags);
    }

    @Override
    void untag(String arn, List<String> names, String region) {
        keys.untag(key(arn, region), names);
    }

    /** A key is deleted seven days later, the API's default, and is gone for the stack from then on. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (ALIAS.equals(resourceType)) {
            CfnDeletes.safeDelete(resourceType, physicalId, () -> keys.deleteAlias(region, physicalId),
                    "ResourceNotFoundException");
            return;
        }
        PaymentCryptographyKey key = keys.findKey(region, physicalId);
        if (key != null && !"DELETE_PENDING".equals(key.getKeyState())) {
            keys.deleteKey(key);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
