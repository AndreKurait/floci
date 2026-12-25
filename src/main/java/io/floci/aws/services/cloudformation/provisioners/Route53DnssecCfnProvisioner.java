package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53.Route53DnssecService;
import io.floci.aws.services.route53.model.KeySigningKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the key-signing keys of a hosted zone, whose {@code Ref} is the zone's id and the key's name joined by
 * {@code |}, and its DNSSEC signing, whose {@code Ref} is the zone's id.
 */
@ApplicationScoped
public class Route53DnssecCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String KEY = "AWS::Route53::KeySigningKey";
    private static final String SIGNING = "AWS::Route53::DNSSEC";
    private static final String ACTIVATE = "route53:ActivateKeySigningKey";
    private static final String DEACTIVATE = "route53:DeactivateKeySigningKey";

    private final Route53DnssecService dnssec;
    private final CfnOperationCaller operationCaller;
    private final CfnResourceAccess access;

    @Inject
    public Route53DnssecCfnProvisioner(Route53DnssecService dnssec, CfnOperationCaller operationCaller,
                                       CfnResourceAccess access) {
        this.dnssec = dnssec;
        this.operationCaller = operationCaller;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(KEY, SIGNING);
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
        String zone = text(values, "HostedZoneId");
        switch (r.getResourceType()) {
            case KEY -> {
                String status = text(values, "Status");
                if (creates) {
                    String name = text(values, "Name");
                    String id = zone + "|" + name;
                    create(type, id, "KeySigningKeyAlreadyExists", () -> dnssec.createKey(zone, name,
                            text(values, "KeyManagementServiceArn"), status, ctx.engine().stackId() + "/" + id,
                            operationCaller.caller(ctx.region())));
                    r.setPhysicalId(id);
                } else if (status != null) {
                    ObjectNode request = request(r.getPhysicalId());
                    boolean activates = KeySigningKey.ACTIVE.equals(status);
                    ctx.requireUpdateCall(r, activates ? ACTIVATE : DEACTIVATE, request);
                    dnssec.findKey(zone, name(r.getPhysicalId())).filter(key -> key.active() != activates)
                            .ifPresent(key -> ctx.undoneBy(r, activates ? DEACTIVATE : ACTIVATE, request));
                    change(r, null, Map.of(), ctx, () -> setStatus(r.getPhysicalId(), status, ctx));
                }
            }
            case SIGNING -> {
                if (creates) {
                    if (dnssec.signing(zone).enabled()) {
                        throw CfnExceptions.alreadyExists(type, zone);
                    }
                    dnssec.enable(zone, operationCaller.caller(ctx.region()));
                    r.setPhysicalId(zone);
                }
            }
            default -> throw new IllegalStateException("Unexpected type " + type);
        }
        settle(r, Map.of(), digest);
    }

    private void setStatus(String id, String status, ProvisionContext ctx) {
        if (KeySigningKey.ACTIVE.equals(status)) {
            dnssec.activateKey(zone(id), name(id), operationCaller.caller(ctx.region()));
        } else {
            dnssec.deactivateKey(zone(id), name(id));
        }
    }

    private static ObjectNode request(String id) {
        return MAPPER.createObjectNode().put("HostedZoneId", zone(id)).put("Name", name(id));
    }

    private static String zone(String id) {
        return id.substring(0, id.indexOf('|'));
    }

    private static String name(String id) {
        return id.substring(id.indexOf('|') + 1);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return dnssec.findKey(zone(physicalId), name(physicalId)).orElse(null);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        KeySigningKey former = MAPPER.treeToValue(held, KeySigningKey.class);
        if (former.active() && dnssec.findKey(zone(physicalId), former.name()).filter(key -> !key.active())
                .isPresent()) {
            // It needs the KMS key as an update to ACTIVE does, for whoever rolls back and for Route 53.
            dnssec.activateKey(zone(physicalId), former.name(), operationCaller.caller(region));
        }
        dnssec.restoreKey(zone(physicalId), former);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (SIGNING.equals(resourceType)) {
                dnssec.disable(physicalId);
            } else {
                if (dnssec.findKey(zone(physicalId), name(physicalId)).filter(KeySigningKey::active).isPresent()) {
                    access.requireGlobal(DEACTIVATE, request(physicalId));
                    dnssec.deactivateKey(zone(physicalId), name(physicalId));
                }
                dnssec.deleteKey(zone(physicalId), name(physicalId));
            }
        }, "NoSuchHostedZone", "NoSuchKeySigningKey", "DNSSECNotFound");
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("A hosted zone's signing has no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("A hosted zone's signing has no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
