package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service.BusPolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

/**
 * Provisions {@code AWS::EventsV2::ResourcePolicy}, the default resource policy of an EventBridge V2 event bus.
 * {@code Ref} is the bus ARN and {@code RevisionId} is the revision the API answers for the policy.
 *
 * <p>{@code PolicyDocument} updates in place and replaces the whole policy. {@code EventBusArn} requires replacement:
 * the new bus gets the policy, and the old bus's policy is deleted once the update commits. A create for a bus that
 * has a default policy fails as a resource handler fails a create of a resource that exists. A failed update puts the
 * previous policy back.
 *
 * <p>Each write is first asked for as the stack's service role, or else the caller of the operation, would be for
 * the same direct request ({@link CfnResourceAccess}): {@code events:PutResourcePolicy} on the bus a create or an
 * update writes, {@code events:DeleteResourcePolicy} on the bus a replacement leaves, and the same actions for each
 * delete or put-back of a rollback. All of an operation's asks are made before it reads or writes any policy.
 */
@ApplicationScoped
public class EventsV2ResourcePolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EventsV2::ResourcePolicy";
    private static final String SNAPSHOT = CfnRollback.EVENTS_V2_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final List<String> READ_ONLY = List.of("RevisionId");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final EventBridgeV2Service service;
    private final CfnResourceAccess access;

    @Inject
    public EventsV2ResourcePolicyCfnProvisioner(EventBridgeV2Service service, CfnResourceAccess access) {
        this.service = service;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean serviceDisabled() {
        return service.isDisabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.eventbridgev2.enabled";
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT);
        JsonNode resolved = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(resolved, READ_ONLY);
        String arn = JsonNodes.asText(resolved.path("EventBusArn"));
        String region = ctx.region();
        String document = document(resolved.path("PolicyDocument"));
        boolean inPlace = ctx.isUpdate() && arn.equals(ctx.priorPhysicalId());
        requirePut(arn, document, region);
        // A stub's id from before this type had a provisioner names no bus, so leaving it asks for nothing.
        if (ctx.isUpdate() && !inPlace && AwsArnUtils.isArn(ctx.priorPhysicalId())) {
            requireDelete(ctx.priorPhysicalId(), region);
        }
        if (service.findEventBus(arn, region).isEmpty()) {
            throw new AwsException("NotFound", "Resource does not exist", 404);
        }
        BusPolicy policy;
        if (inPlace) {
            policy = update(resource, arn, region, document);
        } else {
            policy = create(arn, region, document);
        }
        resource.setPhysicalId(arn);
        resource.getAttributes().put("RevisionId", policy.revisionId());
    }

    private BusPolicy create(String arn, String region, String document) {
        try {
            return put(arn, region, document, "NO_POLICY");
        } catch (AwsException refused) {
            if ("ConflictException".equals(refused.getErrorCode())) {
                throw CfnExceptions.alreadyExists(TYPE, arn);
            }
            throw refused;
        }
    }

    private BusPolicy update(StackResource resource, String arn, String region, String document) {
        BusPolicy current = current(arn, region);
        BusPolicy written = put(arn, region, document, current == null ? "NO_POLICY" : current.revisionId());
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("eventBusArn", arn);
        if (current != null) {
            snapshot.put("document", current.policyDocument());
        }
        resource.getAttributes().put(SNAPSHOT, snapshot.toString());
        return written;
    }

    private BusPolicy put(String arn, String region, String document, String expectedRevisionId) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn).put("PolicyDocument", document)
                .put("ExpectedRevisionId", expectedRevisionId);
        return service.putResourcePolicy(request, region);
    }

    private BusPolicy current(String arn, String region) {
        try {
            return service.getResourcePolicy(MAPPER.createObjectNode().put("ResourceArn", arn), region);
        } catch (AwsException absent) {
            if ("ResourceNotFoundException".equals(absent.getErrorCode())) {
                return null;
            }
            throw absent;
        }
    }

    private static String document(JsonNode node) {
        CfnPropertyTypes.requireType("PolicyDocument", node, JsonNodeType.OBJECT);
        return node.toString();
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /** Deletes the policy a replacement displaced; an in-place update has only its snapshot to spend. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        UpdateCleanupResult replaced = ReplacementCleanup.complete(resource, this::delete);
        if (!replaced.applicable() && resource.getAttributes().containsKey(SNAPSHOT)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return replaced;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(SNAPSHOT);
    }

    /**
     * A replacement deletes the policy it created; an in-place update puts the policy it replaced back, and one that
     * wrote nothing has nothing to undo.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return true;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String arn = JsonNodes.asText(snapshot.path("eventBusArn"));
        if (snapshot.has("document")) {
            String earlier = JsonNodes.asText(snapshot.path("document"));
            ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn).put("PolicyDocument", earlier);
            requirePut(arn, earlier, region);
            resource.getAttributes().put("RevisionId", service.putResourcePolicy(request, region).revisionId());
        } else {
            delete(TYPE, arn, region);
        }
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!AwsArnUtils.isArn(physicalId)) {
            return;
        }
        requireDelete(physicalId, region);
        CfnDeletes.safeDelete("EventBridge V2 resource policy", physicalId,
                () -> service.deleteResourcePolicy(MAPPER.createObjectNode().put("ResourceArn", physicalId), region),
                "ResourceNotFoundException");
    }

    /**
     * Requires that the stack's service role, or the caller of the operation, may put {@code document} as the policy
     * of the bus {@code busArn}.
     *
     * @throws AwsException {@code AccessDenied} when it may not
     */
    private void requirePut(String busArn, String document, String region) {
        ask("PutResourcePolicy", MAPPER.createObjectNode().put("ResourceArn", busArn)
                .put("PolicyDocument", document), region);
    }

    /**
     * Requires that the stack's service role, or the caller of the operation, may delete the policy of the bus
     * {@code busArn}.
     *
     * @throws AwsException {@code AccessDenied} when it may not
     */
    private void requireDelete(String busArn, String region) {
        ask("DeleteResourcePolicy", MAPPER.createObjectNode().put("ResourceArn", busArn), region);
    }

    private void ask(String operation, ObjectNode body, String region) {
        access.require("events:" + operation, body, region);
    }
}
