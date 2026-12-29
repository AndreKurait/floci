package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.KeyPair;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ssm.SsmService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Provisions {@code AWS::EC2::KeyPair}. The key name is the physical id and {@code Ref};
 * {@code Fn::GetAtt} exposes {@code KeyPairId} and {@code KeyFingerprint}.
 *
 * <p>Without {@code PublicKeyMaterial} the key is made by CreateKeyPair, of the {@code KeyType} and
 * in the {@code KeyFormat} the template asks for, and its private key is stored, as on AWS, in the
 * {@code SecureString} parameter {@code /ec2/keypair/<KeyPairId>}. With it the key is imported, its
 * type read from the material, so {@code KeyType} is ignored as AWS documents and {@code KeyFormat}
 * has no private key to format, and nothing is written to Parameter Store. Failed writes clean up
 * any parameter they may have saved before deleting the key. A parameter another client wrote after
 * the new key became visible is preserved, including during cleanup retries.
 *
 * <p>Every property is create-only and {@code KeyName} is required, so the resource is always
 * custom-named. An update that changes another property under the same name is refused, as
 * CloudFormation refuses it; one that changes the name creates the new key and leaves the displaced
 * one for the dispatcher to record through {@link ReplacementCleanup}.
 */
@ApplicationScoped
public class Ec2KeyPairCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(Ec2KeyPairCfnProvisioner.class);
    private static final String TYPE = "AWS::EC2::KeyPair";
    /** The registry schema's enums; EC2 itself takes the same values. */
    private static final List<String> KEY_TYPES = List.of("rsa", "ed25519");
    private static final List<String> KEY_FORMATS = List.of("pem", "ppk");
    private static final CreateOnlyInputs CREATE_ONLY_INPUTS =
            new CreateOnlyInputs("__FlociKeyPairInputs", "__FlociKeyPairPriorInputs");
    /**
     * Created or imported keys still owed a delete, by name to immutable id. Cleanup must not
     * rediscover a different key that reused the name. An entry leaves once its delete succeeds.
     */
    private static final String CREATED_KEYS_ATTR = "__FlociKeyPairCreatedKeys";
    private static final String OWNED_KEY_PREFIX = "__FlociKeyPairOwnedKey/";
    private static final String OWNED_PARAMETER_PREFIX = "__FlociKeyPairOwnedParameter/";
    private static final String UNOWNED_PARAMETERS_ATTR = "__FlociKeyPairUnownedParameters";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private enum ParameterOwnership {
        OWNED,
        UNOWNED
    }

    private final Ec2Service ec2Service;
    private final SsmService ssmService;

    @Inject
    public Ec2KeyPairCfnProvisioner(Ec2Service ec2Service, SsmService ssmService) {
        this.ec2Service = ec2Service;
        this.ssmService = ssmService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> !ec2Service.describeKeyPairs(region, id, List.of()).isEmpty());
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        String name = resolveProperty(props, "KeyName", ctx);
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires KeyName.", 400);
        }
        String keyType = resolveProperty(props, "KeyType", ctx);
        String keyFormat = resolveProperty(props, "KeyFormat", ctx);
        String publicKeyMaterial = resolveProperty(props, "PublicKeyMaterial", ctx);
        requireAllowed("KeyType", keyType, KEY_TYPES);
        requireAllowed("KeyFormat", keyFormat, KEY_FORMATS);
        List<Tag> tags = Ec2Tags.validatedTags(ctx.resolveTags(props, "Tags"));
        ObjectNode inputs = inputs(name, keyType, keyFormat, publicKeyMaterial, tags);

        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        // A dispatcher stub created nothing, so a key that takes over its id is a create.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore)) {
            if (madeFrom(readInputs(CREATE_ONLY_INPUTS.read(attributesBefore), r), inputs)) {
                // No property changed, and a key has nothing that changes in place.
                return;
            }
            ctx.requireReplacement(r, true);
            if (name.equals(ctx.priorPhysicalId())) {
                throw CfnExceptions.customNamedReplacement(name);
            }
        }

        if (publicKeyMaterial != null && publicKeyMaterial.isEmpty()) {
            // What ImportKeyPair answers for an empty PublicKeyMaterial.
            throw new AwsException("MissingParameter", "The request must contain the parameter PublicKeyMaterial", 400);
        }
        if (publicKeyMaterial == null) {
            Map<String, Object> members = new HashMap<>();
            members.put("KeyName", name);
            members.put("KeyType", keyType);
            members.put("KeyFormat", keyFormat);
            Ec2QueryForm.requireCreate("ec2:CreateKeyPair", "key-pair", members, tags, ctx);
        }
        KeyPair key = publicKeyMaterial == null
                ? ec2Service.createKeyPair(ctx.region(), name, keyType, keyFormat)
                : ec2Service.importKeyPair(ctx.region(), name, publicKeyMaterial);
        r.setPhysicalId(key.getKeyName());
        r.getAttributes().put("KeyPairId", key.getKeyPairId());
        r.getAttributes().put("KeyFingerprint", key.getKeyFingerprint());
        CREATE_ONLY_INPUTS.record(r, ctx, attributesBefore, inputs.toString());
        if (ctx.isUpdate()) {
            rememberKey(r, ctx.priorPhysicalId(), attributesBefore.get("KeyPairId"),
                    createdKeyId(attributesBefore, r) != null);
        }
        if (publicKeyMaterial == null) {
            recordParameterOwnership(r, key.getKeyPairId(), ParameterOwnership.UNOWNED);
        }
        try {
            CfnRollback.guarded(r, ctx, true,
                    () -> deleteTrackedKey(r, key, ctx.region()),
                    () -> { },
                    () -> {
                        if (!tags.isEmpty()) {
                            ec2Service.createTags(ctx.region(), List.of(key.getKeyPairId()), tags);
                        }
                        if (publicKeyMaterial == null) {
                            storePrivateKeyParameter(r, key, ctx.region());
                        }
                    });
        } catch (RuntimeException failure) {
            // A create that keeps its key owns it. An update owes the cleanup its delete, by the id noted here.
            if ("true".equals(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR))
                    || ReplacementCleanup.owedPhysicalIds(r).contains(key.getKeyName())) {
                rememberKey(r, key.getKeyName(), key.getKeyPairId(), publicKeyMaterial == null);
            }
            throw failure;
        }
    }

    private void storePrivateKeyParameter(StackResource resource, KeyPair key, String region) {
        // PutParameter can fail after saving the value, so its undo must assume a write was made.
        recordParameterOwnership(resource, key.getKeyPairId(), ParameterOwnership.OWNED);
        try {
            ssmService.putParameter(parameterName(key.getKeyPairId()), key.getKeyMaterial(),
                    "SecureString", null, false, region);
        } catch (AwsException failure) {
            if ("ParameterAlreadyExists".equals(failure.getErrorCode())) {
                // DescribeKeyPairs exposes the new id before this write; another client can claim
                // the parameter in that gap. Record that this write owns nothing, including on a retry.
                recordParameterOwnership(resource, key.getKeyPairId(), ParameterOwnership.UNOWNED);
            }
            throw failure;
        }
    }

    private static void recordParameterOwnership(StackResource resource, String keyPairId,
                                                 ParameterOwnership ownership) {
        Set<String> ids = CfnTrackedSets.read(resource, UNOWNED_PARAMETERS_ATTR);
        if (ownership == ParameterOwnership.UNOWNED) {
            ids.add(keyPairId);
        } else {
            ids.remove(keyPairId);
        }
        CfnTrackedSets.write(resource, UNOWNED_PARAMETERS_ATTR, ids);
    }

    /**
     * The resolved property, or null when it is absent or {@code AWS::NoValue}, directly or as the
     * {@code Fn::If} branch its condition chooses. Every other value is kept as resolved, an empty
     * string included, so a value a parameter supplies acts as the same value written literally.
     */
    private static String resolveProperty(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode value = ctx.engine().omitNoValue(props.get(name));
        return value.isMissingNode() ? null : ctx.engine().resolve(value);
    }

    private static void requireAllowed(String property, String value, List<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw new AwsException("ValidationError",
                    TYPE + " " + property + " must be " + String.join(" or ", allowed) + ", got '" + value + "'", 400);
        }
    }

    /**
     * The create-only properties as resolved, null when absent; tags as a sorted map, because their
     * order is no change, and null when there are none.
     */
    private static ObjectNode inputs(String name, String keyType, String keyFormat, String publicKeyMaterial,
                                     List<Tag> tags) {
        ObjectNode inputs = MAPPER.createObjectNode();
        inputs.put("KeyName", name);
        inputs.put("KeyType", keyType);
        inputs.put("KeyFormat", keyFormat);
        inputs.put("PublicKeyMaterial", publicKeyMaterial);
        if (tags.isEmpty()) {
            inputs.putNull("Tags");
        } else {
            Map<String, String> sortedTags = new TreeMap<>();
            tags.forEach(tag -> sortedTags.put(tag.getKey(), tag.getValue()));
            inputs.set("Tags", MAPPER.valueToTree(sortedTags));
        }
        return inputs;
    }

    /** The inputs a key was recorded with, or null when the resource carries none it can read. */
    private static JsonNode readInputs(String recorded, StackResource r) {
        if (recorded == null || recorded.isEmpty()) {
            return null;
        }
        try {
            JsonNode parsed = MAPPER.readTree(recorded);
            if (parsed.isArray() && parsed.size() == 5) {
                ObjectNode converted = MAPPER.createObjectNode();
                converted.set("KeyName", parsed.get(0));
                converted.put("PublicKeyMaterial", JsonNodes.asText(parsed.get(1)).isEmpty() ? null : JsonNodes.asText(parsed.get(1)));
                converted.put("KeyType", "rsa".equals(JsonNodes.asText(parsed.get(2))) ? null : JsonNodes.asText(parsed.get(2)));
                converted.put("KeyFormat", "pem".equals(JsonNodes.asText(parsed.get(3))) ? null : JsonNodes.asText(parsed.get(3)));
                converted.set("Tags", parsed.get(4).isEmpty() ? NullNode.getInstance() : parsed.get(4));
                return converted;
            }
            return parsed;
        } catch (JacksonException e) {
            LOG.warnv("Unreadable key pair inputs on {0}, treating them as unknown: {1}",
                    r.getLogicalId(), e.getMessage());
            return null;
        }
    }

    /**
     * Whether a key recorded with {@code recorded} was made from {@code inputs}, compared property by
     * property; a property the record lacks counts as absent, so a record written before a property
     * was tracked still matches a template that leaves it out.
     */
    private static boolean madeFrom(JsonNode recorded, ObjectNode inputs) {
        if (recorded == null) {
            return false;
        }
        for (Map.Entry<String, JsonNode> input : inputs.properties()) {
            JsonNode was = recorded.path(input.getKey());
            if (!(was.isMissingNode() ? NullNode.getInstance() : was).equals(input.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static String parameterName(String keyPairId) {
        return "/ec2/keypair/" + keyPairId;
    }

    private void deletePrivateKeyParameter(String keyPairId, String region) {
        String parameter = parameterName(keyPairId);
        CfnDeletes.safeDelete("EC2 key pair private key parameter", parameter,
                () -> ssmService.deleteParameter(parameter, region), "ParameterNotFound");
    }

    /**
     * Deletes the recorded key ID and its owned private-key parameter without deleting a newer key
     * that reused the physical name. Legacy state without an ID uses the name-only deletion path.
     */
    @Override
    public void delete(StackResource resource, String region) {
        // A stub left from before this type had a provisioner names no key.
        if (CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            return;
        }
        String name = resource.getPhysicalId();
        if (deleteRecordedKey(resource, name, region)) {
            return;
        }
        Set<String> unownedParameters = CfnTrackedSets.read(resource, UNOWNED_PARAMETERS_ATTR);
        String keyId = resource.getAttributes().get("KeyPairId");
        if (keyId == null) {
            deleteNamed(name, region, unownedParameters);
            return;
        }
        String generatedId = createdKeyId(resource.getAttributes(), resource);
        deleteKeyById(keyId, region, generatedId != null && !unownedParameters.contains(generatedId));
    }

    /**
     * Name-only deletion for Cloud Control and legacy state without a recorded key id. A key or
     * parameter that is already gone counts as deleted; any other failure keeps the key, so a
     * retry still finds it.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteNamed(physicalId, region, Set.of());
    }

    private void deleteNamed(String name, String region, Set<String> unownedParameters) {
        KeyPair current = findKeyPair(name, region);
        if (current != null) {
            deleteKeyPair(current, region, unownedParameters);
        }
    }

    /** The recorded KeyPairId when the recorded inputs show CreateKeyPair made the key, else null. */
    private static String createdKeyId(Map<String, String> attributes, StackResource r) {
        String recordedId = attributes.get("KeyPairId");
        JsonNode inputs = readInputs(CREATE_ONLY_INPUTS.read(attributes), r);
        return recordedId != null && inputs != null && !inputs.path("PublicKeyMaterial").isString()
                ? recordedId : null;
    }

    private static Map<String, String> createdKeys(StackResource r) {
        Map<String, String> owed = new TreeMap<>();
        JsonNode recorded = readInputs(r.getAttributes().get(CREATED_KEYS_ATTR), r);
        if (recorded != null) {
            recorded.properties().forEach(e -> owed.put(e.getKey(), JsonNodes.asText(e.getValue())));
        }
        return owed;
    }

    private static void putCreatedKeys(StackResource r, Map<String, String> owed) {
        if (owed.isEmpty()) {
            r.getAttributes().remove(CREATED_KEYS_ATTR);
        } else {
            r.getAttributes().put(CREATED_KEYS_ATTR, MAPPER.valueToTree(owed).toString());
        }
    }

    private static void rememberKey(StackResource r, String name, String keyId, boolean generated) {
        if (keyId == null) {
            return;
        }
        Map<String, String> owed = createdKeys(r);
        owed.put(name, keyId);
        putCreatedKeys(r, owed);
        if (!generated) {
            recordParameterOwnership(r, keyId, ParameterOwnership.UNOWNED);
        }
    }

    /**
     * Deletes the recorded key and its owned parameter, dropping the record once deletion succeeds.
     */
    private ReplacementCleanup.Deleter owedDeleter(StackResource r) {
        return (type, name, region) -> {
            Map<String, String> owed = createdKeys(r);
            if (!deleteRecordedKey(r, name, region)) {
                String keyId = owed.get(name);
                Set<String> unowned = CfnTrackedSets.read(r, UNOWNED_PARAMETERS_ATTR);
                if (keyId == null) {
                    deleteNamed(name, region, unowned);
                } else {
                    deleteKeyById(keyId, region, !unowned.contains(keyId));
                }
            }
            if (owed.remove(name) != null) {
                putCreatedKeys(r, owed);
            }
        };
    }

    /** The key pair {@code name} holds, or null when there is none. */
    private KeyPair findKeyPair(String name, String region) {
        try {
            return ec2Service.describeKeyPairs(region, List.of(name), List.of()).getFirst();
        } catch (AwsException e) {
            if (!"InvalidKeyPair.NotFound".equals(e.getErrorCode())) {
                throw e;
            }
            return null;
        }
    }

    private void deleteTrackedKey(StackResource resource, KeyPair key, String region) {
        if (!deleteRecordedKey(resource, key.getKeyName(), region)) {
            deleteKeyPair(key, region, CfnTrackedSets.read(resource, UNOWNED_PARAMETERS_ATTR));
        }
    }

    private boolean deleteRecordedKey(StackResource resource, String name, String region) {
        String id = resource.getAttributes().get(OWNED_KEY_PREFIX + name);
        if (id == null) {
            return false;
        }
        if (Boolean.parseBoolean(resource.getAttributes().get(OWNED_PARAMETER_PREFIX + name))
                && !CfnTrackedSets.read(resource, UNOWNED_PARAMETERS_ATTR).contains(id)) {
            deletePrivateKeyParameter(id, region);
        }
        ec2Service.deleteKeyPair(region, null, id);
        resource.getAttributes().remove(OWNED_KEY_PREFIX + name);
        resource.getAttributes().remove(OWNED_PARAMETER_PREFIX + name);
        return true;
    }

    private void deleteKeyPair(KeyPair key, String region, Set<String> unownedParameters) {
        deleteKeyById(key.getKeyPairId(), region,
                key.getKeyMaterial() != null && !unownedParameters.contains(key.getKeyPairId()));
    }

    /** Deletes by immutable key id, never by a name another key may since hold. */
    private void deleteKeyById(String keyId, String region, boolean ownsParameter) {
        if (ownsParameter) {
            deletePrivateKeyParameter(keyId, region);
        }
        ec2Service.deleteKeyPair(region, null, keyId);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        CREATE_ONLY_INPUTS.clearPrior(resource);
        return ReplacementCleanup.complete(resource, owedDeleter(resource));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        CREATE_ONLY_INPUTS.clearPrior(resource);
        ReplacementCleanup.clear(resource);
        Map<String, String> owed = createdKeys(resource);
        owed.keySet().retainAll(ReplacementCleanup.owedPhysicalIds(resource));
        putCreatedKeys(resource, owed);
        if (owed.isEmpty()) {
            resource.getAttributes().remove(UNOWNED_PARAMETERS_ATTR);
        }
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        attempted.getAttributes().forEach((key, value) -> {
            if (key.startsWith(OWNED_KEY_PREFIX) || key.startsWith(OWNED_PARAMETER_PREFIX)) {
                previous.getAttributes().put(key, value);
            }
        });
        Set<String> unowned = CfnTrackedSets.read(previous, UNOWNED_PARAMETERS_ATTR);
        unowned.addAll(CfnTrackedSets.read(attempted, UNOWNED_PARAMETERS_ATTR));
        CfnTrackedSets.write(previous, UNOWNED_PARAMETERS_ATTR, unowned);
        Map<String, String> owed = createdKeys(previous);
        // The attempt began with the ids of the previous resource, so one that differs is of a key it made.
        createdKeys(attempted).forEach((name, id) -> {
            if (!name.equals(previous.getPhysicalId())) {
                owed.put(name, id);
            }
        });
        putCreatedKeys(previous, owed);
    }

    /**
     * A rename is undone through the cleanup record, which names the displaced key again and deletes
     * the replacement; the displaced key's inputs are put back here, even when that delete fails, as
     * the resource names the displaced key from then on. Any other update changed nothing, so there
     * is nothing to undo.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String replacement = resource.getPhysicalId();
        boolean hasPriorInputs = CREATE_ONLY_INPUTS.hasPrior(resource);
        if (hasPriorInputs) {
            rememberKey(resource, replacement, resource.getAttributes().get("KeyPairId"),
                    createdKeyId(resource.getAttributes(), resource) != null);
        }
        try {
            ReplacementCleanup.rollback(resource, owedDeleter(resource));
        } finally {
            if (hasPriorInputs && !replacement.equals(resource.getPhysicalId())) {
                CREATE_ONLY_INPUTS.restorePrior(resource);
                Map<String, String> owed = createdKeys(resource);
                if (owed.remove(resource.getPhysicalId()) != null) {
                    putCreatedKeys(resource, owed);
                }
            }
        }
        return true;
    }
}
