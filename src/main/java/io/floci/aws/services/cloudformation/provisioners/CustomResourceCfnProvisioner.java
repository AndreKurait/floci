package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationResourceType;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.CustomResourceResponseStore;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Provisions {@code AWS::CloudFormation::CustomResource} and every {@code Custom::*} type, moved out
 * of the former CloudFormation monolith.
 *
 * <p>A custom resource is backed by a Lambda named by its {@code ServiceToken}. CloudFormation
 * invokes that Lambda asynchronously with a request event, so a failed attempt is repeated as for any
 * asynchronous invocation, and the Lambda PUTs its result to the event's {@code ResponseURL} (it does
 * NOT return it). Floci points {@code ResponseURL} at {@code CfnResponseController} and takes the
 * response when it arrives.
 *
 * <p>Each request is sent only where the stack's service role, or the caller of the operation without one, may invoke
 * the function or publish to the topic itself ({@link CfnResourceAccess}), which the policy of another account's has to
 * allow too. A delete that may not be sent fails, as nothing told the handler to delete what it made.
 *
 * <p>The {@code Custom::*} prefix is not enumerable, so it is not listed in {@link #resourceTypes()};
 * {@link CloudFormationResourceRegistry#forType} routes any unmatched {@code Custom::} type here.
 */
@ApplicationScoped
public class CustomResourceCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(CustomResourceCfnProvisioner.class);

    /** Reserved attribute keys used to carry custom-resource state to the later Delete invocation. */
    private static final String CR_SERVICE_TOKEN_ATTR = "__FlociServiceToken";
    private static final String CR_PROPERTIES_ATTR = "__FlociResourceProperties";
    private static final String CR_STACK_ID_ATTR = "__FlociStackId";
    private static final String CR_SERVICE_TIMEOUT_ATTR = "__FlociServiceTimeoutSeconds";
    /** The ids that updates replaced and that still have no Delete, each with its properties and Region. */
    private static final String CR_OWED_DELETES_ATTR = "__FlociCustomResourceOwedDeletes";
    private static final int MAX_DELETE_ATTEMPTS = 3;
    /** {@code ServiceTimeout}'s range and default in seconds: how long CloudFormation waits for the handler's response. */
    private static final int MIN_SERVICE_TIMEOUT_SECONDS = 1;
    private static final int MAX_SERVICE_TIMEOUT_SECONDS = 3600;
    /**
     * How long to wait for a Lambda handler's ResponseURL callback after its invocation ended, when the resource sets
     * no {@code ServiceTimeout}. It only covers a PUT that lands fractionally later, so a handler that never answers
     * fails in seconds rather than after CloudFormation's hour. A resource that sets {@code ServiceTimeout} gets that
     * wait instead, counted from the request.
     */
    private static final Duration CR_RESPONSE_TIMEOUT = Duration.ofSeconds(10);
    /** Prefix of every attribute Floci keeps for itself; the others are the handler's {@code Data}. */
    private static final String RESERVED_ATTR_PREFIX = "__Floci";

    /** The function or topic a request may be sent to now, which {@link #allowed} alone answers. */
    private record AllowedProvider(String serviceToken, String region) {
    }

    private final LambdaService lambdaService;
    private final ObjectMapper objectMapper;
    private final CustomResourceResponseStore customResourceResponseStore;
    private final ContainerReachableEndpoint reachableEndpoint;
    private final SnsService snsService;
    private final SnsKeyAuthorizer topicKeys;
    private final CfnResourceAccess access;

    @Inject
    public CustomResourceCfnProvisioner(LambdaService lambdaService, ObjectMapper objectMapper,
                                        CustomResourceResponseStore customResourceResponseStore,
                                        ContainerReachableEndpoint reachableEndpoint, SnsService snsService,
                                        SnsKeyAuthorizer topicKeys, CfnResourceAccess access) {
        this.snsService = snsService;
        this.topicKeys = topicKeys;
        this.access = access;
        this.lambdaService = lambdaService;
        this.objectMapper = objectMapper;
        this.customResourceResponseStore = customResourceResponseStore;
        this.reachableEndpoint = reachableEndpoint;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::CloudFormation::CustomResource");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        if (props == null || !props.has("ServiceToken")) {
            throw new AwsException("ValidationError",
                    "Custom resource " + r.getLogicalId() + " is missing ServiceToken", 400);
        }
        String serviceToken = engine.resolve(props.get("ServiceToken"));
        if (serviceToken == null || serviceToken.isBlank()) {
            throw new AwsException("ValidationError",
                    "Custom resource " + r.getLogicalId() + " has an unresolved ServiceToken", 400);
        }

        Integer serviceTimeoutSeconds = serviceTimeoutSeconds(props, engine, r.getLogicalId());

        // Resolve intrinsics to concrete values. CloudFormation keeps ServiceToken inside
        // ResourceProperties (and also surfaces it at the top level of the event), so we leave it
        // in place here. CloudFormation stringifies every scalar in ResourceProperties
        // (true -> "true", 5 -> "5") while preserving list/map structure; handlers (e.g. CDK's)
        // rely on this and call String methods on the values, so we must match it.
        JsonNode resolvedProps = engine.resolveNode(props);
        ObjectNode resolved = resolvedProps.isObject()
                ? ((ObjectNode) resolvedProps).deepCopy()
                : objectMapper.createObjectNode();
        ObjectNode resourceProperties = (ObjectNode) stringifyScalars(resolved);

        boolean isUpdate = r.getPhysicalId() != null;
        String requestType = isUpdate ? "Update" : "Create";
        String priorPhysicalId = isUpdate ? r.getPhysicalId() : null;

        // On Update, CloudFormation includes the previous ResourceProperties so the handler can diff.
        // The prior values were stashed at the last create/update; read them before we overwrite below.
        ObjectNode oldResourceProperties = isUpdate ? readStashedProperties(r) : null;

        // CloudFormation invokes a custom resource's Update handler only when its resolved
        // properties changed (UserGuide/template-custom-resources-sns.md: "During a stack update,
        // if no changes are made to a custom resource, CloudFormation will not send any requests
        // to it."). Replaying every custom resource during an unrelated stack update can repeat
        // non-idempotent side effects. The prior resolved properties are already stashed on the
        // resource, so an exact match is a safe no-op that preserves physical ID and attributes.
        if (oldResourceProperties != null && oldResourceProperties.equals(resourceProperties)) {
            return;
        }

        // CloudFormation fails this update before sending anything, so no handler owes a rollback.
        String priorServiceToken = isUpdate ? r.getAttributes().get(CR_SERVICE_TOKEN_ATTR) : null;
        if (priorServiceToken != null && !priorServiceToken.equals(serviceToken)) {
            throw new AwsException("ValidationError", "Modifying service token is not allowed.", 400);
        }
        // Asked before the snapshot, so that an update no handler was sent owes no rollback.
        AllowedProvider provider = allowed(serviceToken, region);

        String stackId = stackIdOrMinted(engine.stackId(), region, ctx.accountId(), ctx.stackName());
        // Kept before the handler runs, so the rollback of a failed Update sends the same stack id.
        r.getAttributes().put(CR_STACK_ID_ATTR, stackId);
        // A resource stashed without its properties has none to roll back to.
        if (oldResourceProperties != null) {
            snapshotBeforeUpdate(r, oldResourceProperties, resourceProperties, region);
        }
        if (serviceTimeoutSeconds == null) {
            r.getAttributes().remove(CR_SERVICE_TIMEOUT_ATTR);
        } else {
            r.getAttributes().put(CR_SERVICE_TIMEOUT_ATTR, Integer.toString(serviceTimeoutSeconds));
        }
        JsonNode response = invokeCustomResourceHandler(provider, requestType, r.getLogicalId(),
                r.getResourceType(), priorPhysicalId, resourceProperties, oldResourceProperties,
                stackId, serviceTimeoutSeconds == null ? null : Duration.ofSeconds(serviceTimeoutSeconds));
        requireSuccess(response);

        String returnedPhysicalId = JsonNodes.asText(response.path("PhysicalResourceId"), null);
        if (returnedPhysicalId != null && !returnedPhysicalId.isBlank()) {
            r.setPhysicalId(returnedPhysicalId);
        } else if (priorPhysicalId != null) {
            r.setPhysicalId(priorPhysicalId);
        } else {
            r.setPhysicalId(r.getLogicalId() + "-" + UUID.randomUUID().toString().substring(0, 12));
        }

        // Data.* become Fn::GetAtt attributes on the custom resource.
        putData(r, response.path("Data"));

        // Stash what a later Delete invocation needs (delete() only gets the StackResource).
        r.getAttributes().put(CR_SERVICE_TOKEN_ATTR, serviceToken);
        r.getAttributes().put(CR_PROPERTIES_ATTR, resourceProperties.toString());
    }

    @Override
    public void delete(StackResource r, String region) {
        ObjectNode stashed = readStashedProperties(r);
        deleteWith(r, stashed != null ? stashed : objectMapper.createObjectNode(), region);
    }

    @Override
    public Optional<String> deleteRefusal(StackResource r, String region) {
        String serviceToken = r.getAttributes().get(CR_SERVICE_TOKEN_ATTR);
        if (serviceToken == null || serviceToken.isBlank()) {
            return Optional.empty();
        }
        try {
            allowed(serviceToken, region);
            return Optional.empty();
        } catch (AwsException refused) {
            return Optional.of(refused.getMessage());
        }
    }

    /**
     * Requires that the operation being run may send {@code serviceToken} a request now, as a direct Invoke or Publish
     * by its service role or caller would: with the policy of the function or the topic, and the key of an encrypted
     * topic.
     *
     * @throws AwsException the refusal of the direct request
     */
    private AllowedProvider allowed(String serviceToken, String region) {
        ObjectNode request = objectMapper.createObjectNode();
        if (isSnsTopic(serviceToken)) {
            String topicRegion = AwsArnUtils.parse(serviceToken).region();
            access.require("sns:Publish", request.put("TopicArn", serviceToken), topicRegion);
            access.requester(topicRegion).ifPresent(caller -> topicKeys.requireProducer(caller, serviceToken));
        } else {
            access.require("lambda:Invoke", request.put("FunctionName", serviceToken), region);
        }
        return new AllowedProvider(serviceToken, region);
    }

    /**
     * Sends the Delete. "If a FAILED response or no response is returned, the operation fails"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/template-custom-resources.html), as also for a
     * function that is gone.
     *
     * @throws AwsException when the handler may not be sent the Delete, fails it or does not answer it
     */
    private void deleteWith(StackResource r, ObjectNode resourceProperties, String region) {
        String serviceToken = r.getAttributes().get(CR_SERVICE_TOKEN_ATTR);
        if (serviceToken == null || serviceToken.isBlank()) {
            LOG.debugv("Custom resource {0} has no stored ServiceToken; skipping Delete", r.getLogicalId());
            return;
        }
        try {
            requireSuccess(invokeDelete(allowed(serviceToken, region), r, r.getPhysicalId(), resourceProperties));
        } catch (AwsException failure) {
            // The 404 of a function or topic that is gone would tell the stack that the resource is.
            throw new AwsException("CustomResourceFailed", failure.getMessage(), 400);
        }
    }

    private JsonNode invokeDelete(AllowedProvider provider, StackResource r, String physicalId,
                                  ObjectNode resourceProperties) {
        // A resource stashed before the stack id was recorded has none, and delete() has no stack.
        String stackId = stackIdOrMinted(r.getAttributes().get(CR_STACK_ID_ATTR), provider.region(),
                accountFromArn(provider.serviceToken()), "");
        return invokeCustomResourceHandler(provider, "Delete", r.getLogicalId(), r.getResourceType(),
                physicalId, resourceProperties, null, stackId, storedServiceTimeout(r));
    }

    /** An update whose handler answered a new PhysicalResourceId replaced the resource. */
    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return replacedPhysicalId(resource) != null || !owedDeletes(resource).isEmpty();
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        List<ObjectNode> owed = owedDeletes(resource);
        if (!owed.isEmpty()) {
            return JsonNodes.asText(owed.getFirst().path("physicalId"));
        }
        return "Retain".equals(resource.getUpdateReplacePolicy()) ? null : replacedPhysicalId(resource);
    }

    /**
     * Sends the id a committed update replaced a Delete with the properties it had, as CloudFormation
     * does in UPDATE_COMPLETE_CLEANUP_IN_PROGRESS, and so each id an update left failed replaced before. One attempt
     * per call for each: the count lives on the resource, and a handler that keeps failing leaves the update
     * committed.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        boolean updated = resource.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        oweReplaced(resource);
        List<ObjectNode> owed = owedDeletes(resource);
        if (owed.isEmpty()) {
            return updated ? new UpdateCleanupResult(true, true, null, 0, null) : UpdateCleanupResult.notApplicable();
        }
        List<ObjectNode> failed = owed.stream().filter(entry -> !deleted(resource, entry)).toList();
        writeOwedDeletes(resource, failed);
        if (failed.isEmpty()) {
            return new UpdateCleanupResult(true, true, JsonNodes.asText(owed.getFirst().path("physicalId")), 0, null);
        }
        ObjectNode next = Collections.min(failed, Comparator.comparingInt(CustomResourceCfnProvisioner::attempts));
        return new UpdateCleanupResult(true, false, JsonNodes.asText(next.path("physicalId")), attempts(next),
                JsonNodes.asText(next.path("cleanupFailureReason")));
    }

    /** One attempt at the Delete of {@code entry}, unless it has had all of them. */
    private boolean deleted(StackResource resource, ObjectNode entry) {
        if (attempts(entry) >= MAX_DELETE_ATTEMPTS) {
            return false;
        }
        try {
            AllowedProvider provider = allowed(resource.getAttributes().get(CR_SERVICE_TOKEN_ATTR),
                    JsonNodes.asText(entry.path("region")));
            requireSuccess(invokeDelete(provider, resource, JsonNodes.asText(entry.path("physicalId")),
                    (ObjectNode) entry.get("properties")));
            return true;
        } catch (AwsException e) {
            entry.put("cleanupAttempts", attempts(entry) + 1).put("cleanupFailureReason", e.getMessage());
            return false;
        }
    }

    private static int attempts(ObjectNode entry) {
        return JsonNodes.asInt(entry.path("cleanupAttempts"), 0);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        writeOwedDeletes(resource, owedDeletes(resource).stream()
                .filter(entry -> attempts(entry) < MAX_DELETE_ATTEMPTS).toList());
    }

    /** The id the update replaced keeps its Delete: the snapshot that names it goes with the next update. */
    @Override
    public void oweReplaced(StackResource resource) {
        String replaced = "Retain".equals(resource.getUpdateReplacePolicy()) ? null : replacedPhysicalId(resource);
        if (replaced != null) {
            JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
            List<ObjectNode> owed = new ArrayList<>(owedDeletes(resource));
            owed.removeIf(entry -> replaced.equals(JsonNodes.asText(entry.path("physicalId"))));
            ObjectNode entry = objectMapper.createObjectNode().put("physicalId", replaced)
                    .put("region", JsonNodes.asText(snapshot.path("region")));
            entry.set("properties", snapshot.get("properties"));
            owed.add(entry);
            writeOwedDeletes(resource, owed);
        }
        resource.getAttributes().remove(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
    }

    /** The replaced ids that are owed a Delete, but the one the resource has again. */
    private List<ObjectNode> owedDeletes(StackResource resource) {
        String raw = resource.getAttributes().get(CR_OWED_DELETES_ATTR);
        List<ObjectNode> owed = new ArrayList<>();
        if (raw != null) {
            objectMapper.readTree(raw).forEach(entry -> {
                if (!JsonNodes.asText(entry.path("physicalId")).equals(resource.getPhysicalId())) {
                    owed.add((ObjectNode) entry);
                }
            });
        }
        return owed;
    }

    private void writeOwedDeletes(StackResource resource, List<ObjectNode> owed) {
        if (owed.isEmpty()) {
            resource.getAttributes().remove(CR_OWED_DELETES_ATTR);
        } else {
            resource.getAttributes().put(CR_OWED_DELETES_ATTR,
                    objectMapper.createArrayNode().addAll(owed).toString());
        }
    }

    /** The physical id the update replaced, or null when there is no update or it kept its id. */
    private static String replacedPhysicalId(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        String priorPhysicalId = snapshot == null ? null : CfnRollback.snapshotText(snapshot, "physicalId");
        return priorPhysicalId == null || priorPhysicalId.equals(resource.getPhysicalId()) ? null : priorPhysicalId;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return rollbackUpdate(resource, event -> { });
    }

    /**
     * An Update that reached the handler and then failed keeps its copy for {@link #rollbackUpdate},
     * because CloudFormation sends that handler the old properties back too.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Undoes an update that reached the handler, as CloudFormation does, whether the handler applied
     * it or failed it. An update that replaced the resource gets a Delete for the replacement, and
     * the resource points back at the one it displaced. One that kept the physical id gets a second
     * Update carrying the old properties, with the attempted ones as OldResourceProperties. A
     * handler that fails that Update fails the rollback, and the snapshot stays for another attempt. So does an
     * Update that may not be sent.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress) {
        String raw = resource.getAttributes().get(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the custom resource update snapshot for "
                    + resource.getLogicalId(), e);
        }
        String priorPhysicalId = JsonNodes.asText(snapshot.path("physicalId"));
        ObjectNode oldProperties = (ObjectNode) snapshot.get("properties");
        ObjectNode attemptedProperties = (ObjectNode) snapshot.get("attempted");
        String region = JsonNodes.asText(snapshot.path("region"));
        String currentPhysicalId = resource.getPhysicalId();
        // CloudFormation holds the rollback target as the resource's properties even when the handler
        // fails it: a later Delete, or the next update's OldResourceProperties, carries them.
        resource.getAttributes().put(CR_PROPERTIES_ATTR, oldProperties.toString());
        if (!priorPhysicalId.equals(currentPhysicalId)) {
            deleteDisplaced(resource, attemptedProperties, region, progress);
            resource.setPhysicalId(priorPhysicalId);
            replaceData(resource, snapshot.path("attributes"));
        } else {
            ProvisionContext.report(progress, currentPhysicalId, "UPDATE_IN_PROGRESS", null);
            String serviceToken = resource.getAttributes().get(CR_SERVICE_TOKEN_ATTR);
            String stackId = stackIdOrMinted(resource.getAttributes().get(CR_STACK_ID_ATTR), region,
                    accountFromArn(serviceToken), "");
            JsonNode response = invokeCustomResourceHandler(allowed(serviceToken, region), "Update",
                    resource.getLogicalId(), resource.getResourceType(), currentPhysicalId, oldProperties,
                    attemptedProperties, stackId, storedServiceTimeout(resource));
            requireSuccess(response);
            String returnedPhysicalId = JsonNodes.asText(response.path("PhysicalResourceId"), null);
            if (returnedPhysicalId != null && !returnedPhysicalId.isBlank()
                    && !returnedPhysicalId.equals(currentPhysicalId)) {
                // Floci has no rollback cleanup phase, so the id the rollback displaced goes now.
                deleteDisplaced(resource, attemptedProperties, region, progress);
                resource.setPhysicalId(returnedPhysicalId);
            }
            replaceData(resource, response.path("Data"));
        }
        resource.getAttributes().remove(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Sends the id a rollback displaces its Delete. CloudFormation does so once the stack is rolled back, so one that
     * may not be sent, or that the handler does not do, is reported and fails nothing.
     */
    private void deleteDisplaced(StackResource resource, ObjectNode properties, String region,
                                 Consumer<StackEvent> progress) {
        try {
            deleteWith(resource, properties, region);
        } catch (AwsException failure) {
            ProvisionContext.report(progress, resource.getPhysicalId(), "DELETE_FAILED", failure.getMessage());
        }
    }

    /**
     * Keeps what the resource has before an Update reaches its handler, so {@link #rollbackUpdate}
     * can send the old properties back: the physical id, the old and the attempted properties, the
     * region and the {@code Data} attributes.
     */
    private void snapshotBeforeUpdate(StackResource r, ObjectNode oldResourceProperties,
                                      ObjectNode attemptedProperties, String region) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("physicalId", r.getPhysicalId());
        snapshot.set("properties", oldResourceProperties);
        snapshot.set("attempted", attemptedProperties);
        snapshot.put("region", region);
        ObjectNode attributes = snapshot.putObject("attributes");
        r.getAttributes().forEach((key, value) -> {
            if (!key.startsWith(RESERVED_ATTR_PREFIX)) {
                attributes.put(key, value);
            }
        });
        r.getAttributes().put(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private static void requireSuccess(JsonNode response) {
        if (!"SUCCESS".equals(JsonNodes.asText(response.path("Status"), "FAILED"))) {
            throw new AwsException("CustomResourceFailed",
                    "Custom resource handler reported FAILED: "
                            + JsonNodes.asText(response.path("Reason"), "(no reason given)"), 400);
        }
    }

    private static void putData(StackResource r, JsonNode data) {
        if (data.isObject()) {
            data.properties().iterator().forEachRemaining(e -> {
                if (!e.getKey().startsWith(RESERVED_ATTR_PREFIX)) {
                    r.getAttributes().put(e.getKey(), nodeToAttributeValue(e.getValue()));
                }
            });
        }
    }

    private static void replaceData(StackResource r, JsonNode data) {
        r.getAttributes().keySet().removeIf(key -> !key.startsWith(RESERVED_ATTR_PREFIX));
        putData(r, data);
    }

    // Reads the ResourceProperties stashed at the last create/update (CR_PROPERTIES_ATTR).
    // Returns null when nothing is stashed or it cannot be parsed.
    private ObjectNode readStashedProperties(StackResource r) {
        String stored = r.getAttributes().get(CR_PROPERTIES_ATTR);
        if (stored == null) {
            return null;
        }
        try {
            JsonNode parsed = objectMapper.readTree(stored);
            return parsed.isObject() ? (ObjectNode) parsed : null;
        } catch (Exception e) {
            LOG.debugv("Could not parse stored properties for custom resource {0}: {1}",
                    r.getLogicalId(), e.getMessage());
            return null;
        }
    }

    /**
     * {@code ServiceTimeout}: "The maximum time, in seconds, that can elapse before the custom resource operation
     * times out", 1 to 3600, 3600 by default (AWS::CloudFormation::CustomResource).
     */
    private static Integer serviceTimeoutSeconds(JsonNode props, CloudFormationTemplateEngine engine, String logicalId) {
        if (!props.hasNonNull("ServiceTimeout")) {
            return null;
        }
        String text = engine.resolve(props.get("ServiceTimeout"));
        try {
            int seconds = Integer.parseInt(text.trim());
            if (seconds >= MIN_SERVICE_TIMEOUT_SECONDS && seconds <= MAX_SERVICE_TIMEOUT_SECONDS) {
                return seconds;
            }
        } catch (NumberFormatException notANumber) {
            // reported below
        }
        throw new AwsException("ValidationError", "Custom resource " + logicalId + " has an invalid ServiceTimeout '"
                + text + "': it must be a number of seconds from " + MIN_SERVICE_TIMEOUT_SECONDS + " to "
                + MAX_SERVICE_TIMEOUT_SECONDS + ".", 400);
    }

    private static Duration storedServiceTimeout(StackResource r) {
        String stored = r.getAttributes().get(CR_SERVICE_TIMEOUT_ATTR);
        try {
            return stored == null ? null : Duration.ofSeconds(Integer.parseInt(stored));
        } catch (NumberFormatException damaged) {
            return null;
        }
    }

    private static boolean isSnsTopic(String serviceToken) {
        return AwsArnUtils.isArnFor(serviceToken, "sns");
    }

    private JsonNode invokeCustomResourceHandler(AllowedProvider provider, String requestType, String logicalId,
                                                 String resourceType, String physicalId,
                                                 ObjectNode resourceProperties, ObjectNode oldResourceProperties,
                                                 String stackId, Duration serviceTimeout) {
        String serviceToken = provider.serviceToken();
        String region = provider.region();
        String token = customResourceResponseStore.register();
        String requestId = UUID.randomUUID().toString();
        try {
            ObjectNode event = objectMapper.createObjectNode();
            event.put("RequestType", requestType);
            event.put("ResponseURL", reachableEndpoint.customResourceResponseBaseUrl(region) + "/cfn-response/" + token);
            event.put("StackId", stackId);
            event.put("RequestId", requestId);
            event.put("ResourceType", resourceType);
            event.put("LogicalResourceId", logicalId);
            if (physicalId != null) {
                event.put("PhysicalResourceId", physicalId);
            }
            event.put("ServiceToken", serviceToken);
            event.set("ResourceProperties", resourceProperties);
            if (oldResourceProperties != null) {
                event.set("OldResourceProperties", oldResourceProperties);
            }

            if (isSnsTopic(serviceToken)) {
                // "The service token ... is the Amazon SNS topic ARN": CloudFormation publishes the request to the
                // topic and waits, up to ServiceTimeout, for whatever consumes it to answer on the ResponseURL.
                if (snsService == null) {
                    throw new AwsException("CustomResourceFailed",
                            "Custom resource " + logicalId + " names an SNS topic, which this deployment cannot publish to", 500);
                }
                snsService.publish(serviceToken, null, objectMapper.writeValueAsString(event), null,
                        AwsArnUtils.parse(serviceToken).region());
                return customResourceResponseStore.await(token,
                        serviceTimeout == null ? Duration.ofSeconds(MAX_SERVICE_TIMEOUT_SECONDS) : serviceTimeout);
            }

            long sent = System.nanoTime();
            CompletableFuture<InvokeResult> invocation = lambdaService.invokeEvent(region, serviceToken,
                    objectMapper.writeValueAsBytes(event));
            JsonNode response = customResourceResponseStore.awaitDuring(token, invocation,
                    serviceTimeout == null ? Duration.ofSeconds(MAX_SERVICE_TIMEOUT_SECONDS) : serviceTimeout);
            if (response != null) {
                return response;
            }
            InvokeResult result = invocation.join();
            // CloudFormation would wait out the ServiceTimeout here. No attempt follows, so nothing can answer any more.
            if (result.getFunctionError() != null) {
                String body = result.getPayload() != null
                        ? new String(result.getPayload(), StandardCharsets.UTF_8) : "";
                throw new AwsException("CustomResourceFailed",
                        "Custom resource handler errored (" + result.getFunctionError() + "): " + body, 400);
            }

            // A handler may answer from its own invocation or long after it returns: a resource that sets
            // ServiceTimeout waits that long, as on CloudFormation.
            return serviceTimeout == null
                    ? customResourceResponseStore.await(token, CR_RESPONSE_TIMEOUT, serviceToken, region)
                    : customResourceResponseStore.await(token, serviceTimeout.minusNanos(System.nanoTime() - sent));
        } catch (AwsException e) {
            throw e;
        } catch (TimeoutException e) {
            throw new AwsException("CustomResourceTimeout",
                    "Timed out waiting for custom resource " + logicalId
                            + " to PUT its response to ResponseURL: " + e.getMessage()
                            + ". CloudFormation did not receive a response from your Custom Resource"
                            + (serviceTimeout == null ? "" : " within its ServiceTimeout of "
                                    + serviceTimeout.toSeconds() + " seconds")
                            + ". Please check your logs for requestId [" + requestId + "].", 504);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("CustomResourceFailed",
                    "Interrupted while waiting for custom resource " + logicalId, 500);
        } catch (Exception e) {
            throw new AwsException("CustomResourceFailed",
                    "Failed to invoke custom resource " + logicalId + ": " + e.getMessage(), 500);
        } finally {
            customResourceResponseStore.discard(token);
        }
    }

    private static String nodeToAttributeValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        return node.isValueNode() ? JsonNodes.asText(node) : node.toString();
    }

    /**
     * Mirrors CloudFormation's stringification of custom-resource ResourceProperties: every scalar
     * (boolean, number, text) becomes a string, while object and array structure is preserved.
     * Null is left as-is.
     */
    private JsonNode stringifyScalars(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            node.properties().iterator().forEachRemaining(e -> out.set(e.getKey(), stringifyScalars(e.getValue())));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = objectMapper.createArrayNode();
            node.forEach(e -> out.add(stringifyScalars(e)));
            return out;
        }
        return objectMapper.getNodeFactory().textNode(JsonNodes.asText(node));
    }

    /**
     * The {@code StackId} a request carries: the id of the stack that contains the resource, the
     * value {@code Ref AWS::StackId} returns. A resource with no stack ARN, one provisioned through
     * Cloud Control or one stashed before the id was recorded, gets one minted in its place.
     */
    private static String stackIdOrMinted(String stackId, String region, String accountId, String stackName) {
        if (AwsArnUtils.isArn(stackId)) {
            return stackId;
        }
        return AwsArnUtils.Arn.of("cloudformation", region, accountId, CloudFormationResourceType.STACK.prefix()
                + (stackName == null ? "" : stackName) + "/" + UUID.randomUUID()).toString();
    }

    private static String accountFromArn(String arn) {
        String account = AwsArnUtils.accountOrDefault(arn, "000000000000");
        return account.matches("\\d{12}") ? account : "000000000000";
    }
}
