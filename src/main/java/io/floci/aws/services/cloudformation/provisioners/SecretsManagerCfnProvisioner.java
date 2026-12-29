package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.secretsmanager.RandomPasswordGenerator;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.SecretsManagerService.ReplicaRegion;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Provisions {@code AWS::SecretsManager::Secret}.
 *
 * <p>Extracted from the former CloudFormation monolith. The sibling type
 * {@code AWS::SecretsManager::SecretTargetAttachment} lives in
 * {@link SecretTargetAttachmentCfnProvisioner} instead of here, because it has to read an RDS or
 * DocumentDB endpoint to build the connection detail it writes into the secret, so it needs three
 * services where this one needs only its own.
 *
 * <p>The secret deletes by physical id alone, so the id-only delete override serves it.
 */
@ApplicationScoped
public class SecretsManagerCfnProvisioner extends UntaggedCfnLifecycle {

    private static final String TYPE = "AWS::SecretsManager::Secret";
    /** Whether the secret's name came from the template or was generated, so a removed explicit name replaces. */
    private static final String NAME_MODE_ATTR = "FlociSecretNameMode";
    private static final String NAME_MODE_EXPLICIT = "explicit";
    private static final String NAME_MODE_GENERATED = "generated";
    /** The GenerateSecretString configuration the current value was generated from, so only a change regenerates. */
    private static final String GENERATE_IDENTITY_ATTR = "FlociSecretGenerateIdentity";
    /**
     * Recorded when the value did not come from GenerateSecretString, so a later switch to it is a
     * change that generates. An absent attribute means a record from before this was tracked.
     */
    private static final String GENERATE_IDENTITY_NONE = "none";
    private static final int GENERATED_NAME_SUFFIX_LENGTH = 12;
    private static final String CURRENT_STAGE = "AWSCURRENT";

    private static final Logger LOG = Logger.getLogger(SecretsManagerCfnProvisioner.class);

    private final SecretsManagerService secretsManagerService;
    private final SecretKeyAuthorizer secretKeys;
    private final CfnOperationCaller operationCaller;

    @Inject
    public SecretsManagerCfnProvisioner(SecretsManagerService secretsManagerService, SecretKeyAuthorizer secretKeys,
                                        CfnOperationCaller operationCaller) {
        this.secretsManagerService = secretsManagerService;
        this.secretKeys = secretKeys;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (!TYPE.equals(r.getResourceType())) {
            throw new IllegalStateException(
                    "SecretsManagerCfnProvisioner received an unsupported type: " + r.getResourceType());
        }
        provisionSecret(r, props, ctx);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!TYPE.equals(resourceType)) {
            throw new IllegalStateException(
                    "SecretsManagerCfnProvisioner received an unsupported type: " + resourceType);
        }
        deleteSecretSafe(physicalId, region, true);
    }

    /**
     * Deletes the secret an update replaced the way DeleteSecret does, scheduled with its recovery
     * window and its value kept, so a rename made by mistake can still be undone with RestoreSecret.
     * The secret a failed update created, and a stack delete, remove theirs at once as before.
     */
    @Override
    ReplacementCleanup.Deleter displacedDeleter(StackResource resource) {
        return (resourceType, physicalId, region) -> deleteSecretSafe(physicalId, region, false);
    }

    /**
     * What a secret had before an update changed it in place.
     *
     * @param version the ID of the current version; its value is never kept outside the service
     * @param madeVersion the version the update stored, null when it stored none
     * @param replicas the key of the replica in each Region, null for the AWS managed one
     * @param attributes what the stack keeps on the resource to tell a change of its name or value
     */
    @RegisterForReflection
    record PriorSecret(String description, String kmsKeyId, String type, String version, String madeVersion,
                       Map<String, String> replicas, Map<String, String> attributes) {
    }

    @Override
    Object heldOf(StackResource owner, String region) {
        Secret secret = secretsManagerService.describeSecret(owner.getPhysicalId(), region);
        Map<String, String> attributes = new LinkedHashMap<>(owner.getAttributes());
        attributes.keySet().retainAll(List.of(NAME_MODE_ATTR, GENERATE_IDENTITY_ATTR));
        return new PriorSecret(secret.getDescription(), secret.getKmsKeyId(), secret.getType(),
                secret.getCurrentVersionId(), null, replicaKeys(secret), attributes);
    }

    @Override
    Object held(String resourceType, String arn, String region) {
        throw new UnsupportedOperationException("A secret is held with what the stack keeps on it");
    }

    @Override
    void restore(String resourceType, String arn, JsonNode held, String region) {
        PriorSecret before = MAPPER.convertValue(held, PriorSecret.class);
        secretsManagerService.restoreSecretSettings(arn, before.description(), before.kmsKeyId(), before.type(),
                region);
        Secret secret = secretsManagerService.describeSecret(arn, region);
        // A value somebody stored after the update's own is newer than both, so it stays.
        if (before.version() != null && before.madeVersion() != null
                && before.madeVersion().equals(secret.getCurrentVersionId())) {
            secretsManagerService.updateSecretVersionStage(arn, before.version(), before.madeVersion(),
                    CURRENT_STAGE, region);
        }
        Map<String, String> replicas = replicaKeys(secret);
        List<String> added = replicas.keySet().stream().filter(key -> !before.replicas().containsKey(key)).toList();
        if (!added.isEmpty()) {
            secretsManagerService.removeRegionsFromReplication(arn, added, region);
        }
        List<ReplicaRegion> missing = before.replicas().entrySet().stream()
                .filter(replica -> !replicas.containsKey(replica.getKey())
                        || !Objects.equals(replicas.get(replica.getKey()), replica.getValue()))
                .map(replica -> new ReplicaRegion(replica.getKey(), replica.getValue())).toList();
        if (!missing.isEmpty()) {
            replicate(arn, missing, region);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        undoUpdate(resource);
        MovedTags.restore(resource, this::tagCalls);
        if (snapshot != null) {
            JsonNode before = snapshot.path("held").path("attributes");
            for (String attribute : List.of(NAME_MODE_ATTR, GENERATE_IDENTITY_ATTR)) {
                if (before.hasNonNull(attribute)) {
                    resource.getAttributes().put(attribute, text(before, attribute));
                } else {
                    resource.getAttributes().remove(attribute);
                }
            }
        }
        return true;
    }

    private static Map<String, String> tagMap(Secret secret) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (secret.getTags() != null) {
            secret.getTags().forEach(tag -> tags.put(tag.key(), tag.value()));
        }
        return tags;
    }

    private static Map<String, String> replicaKeys(Secret secret) {
        Map<String, String> replicas = new LinkedHashMap<>();
        if (secret.getReplicationStatus() != null) {
            secret.getReplicationStatus().forEach(replica -> replicas.put(replica.region(), replica.kmsKeyId()));
        }
        return replicas;
    }

    /**
     * Create, or on {@code UpdateStack} reconcile in place. {@code Name} is the only create-only
     * property in the registry schema, so a secret whose name is unchanged (or was generated and
     * is therefore kept stable) is updated where it stands: description, KMS key, type and tags are
     * driven to the template, an explicit {@code SecretString} that differs from the current
     * value becomes a new version, and a changed {@code GenerateSecretString} configuration
     * generates a new one (the registry's update handler holds {@code GetRandomPassword} for
     * exactly that), while an unchanged one leaves the value alone so a no-op update does not
     * rotate the password. A changed explicit name, or an explicit name dropped from the
     * template, is a replacement, as on AWS: a new secret is created, and the engine schedules the
     * displaced one for deletion once the update commits, or deletes the new one if it rolls back.
     */
    private void provisionSecret(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        String region = ctx.region();
        Secret prior = priorSecret(ctx.priorPhysicalId(), region);
        String explicitName = ctx.resolveOptional(props, "Name");
        boolean hasExplicitName = explicitName != null && !explicitName.isBlank();
        String previousNameMode = r.getAttributes().get(NAME_MODE_ATTR);
        if (previousNameMode == null && prior != null) {
            // Stacks persisted before the mode was recorded: a generated name always has the shape
            // generatePhysicalName produces, so anything else must have been explicit.
            previousNameMode = isGeneratedName(prior.getName(), ctx.stackName(), r.getLogicalId())
                    ? NAME_MODE_GENERATED : NAME_MODE_EXPLICIT;
        }
        boolean explicitNameRemoved = prior != null && !hasExplicitName
                && NAME_MODE_EXPLICIT.equals(previousNameMode);
        String name;
        if (hasExplicitName) {
            name = explicitName;
        } else if (prior != null && !explicitNameRemoved) {
            name = prior.getName();
        } else {
            name = ctx.generatePhysicalName(r.getLogicalId(), 512, false);
        }
        String description = ctx.resolveOptional(props, "Description");
        String kmsKeyId = ctx.resolveOptional(props, "KmsKeyId");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        JsonNode generate = generateSecretStringNode(props, ctx);
        String generateIdentity = generate == null ? null : generate.toString();
        List<ReplicaRegion> replicas = replicaRegions(ctx.engine(), props);

        Secret secret;
        if (prior != null && name.equals(prior.getName())) {
            secret = prior;
            r.setPhysicalId(prior.getArn());
            boolean leavesReplicas = ctx.leaves(TYPE, props, "ReplicaRegions");
            if (!leavesReplicas) {
                requireReplicas(r, prior, missing(prior, replicas), ctx);
            }
            Runnable update = () -> {
                reconcileExisting(r, prior, props, description, kmsKeyId, tags, generate, generateIdentity, ctx);
                if (!leavesReplicas) {
                    reconcileReplicas(prior, replicas, ctx);
                }
            };
            if (ctx.changesTagsAlone(r)) {
                // Its undo puts back the tags, and leaves the settings as they are by then.
                update.run();
            } else {
                change(r, ctx, update);
            }
        } else {
            ctx.requireCreate(r, props, prior != null);
            String value = resolveSecretValue(props, ctx);
            secret = secretsManagerService.createSecretOfType(name, value, null, description, kmsKeyId,
                    ctx.resolveOptional(props, "Type"), tagList(tags), region);
            r.setPhysicalId(secret.getArn());
            if (!replicas.isEmpty()) {
                String arn = secret.getArn();
                CfnRollback.guarded(r, ctx, true, () -> deleteSecretSafe(arn, region, true), () -> { },
                        () -> replicate(arn, replicas, region));
            }
        }
        r.setPhysicalId(secret.getArn());
        r.getAttributes().put("Id", secret.getArn());
        r.getAttributes().put("Arn", secret.getArn());
        r.getAttributes().put("Name", name);
        r.getAttributes().put(NAME_MODE_ATTR, hasExplicitName ? NAME_MODE_EXPLICIT : NAME_MODE_GENERATED);
        r.getAttributes().put(GENERATE_IDENTITY_ATTR,
                generateIdentity != null ? generateIdentity : GENERATE_IDENTITY_NONE);
    }

    private static List<ReplicaRegion> replicaRegions(CloudFormationTemplateEngine engine, JsonNode props) {
        JsonNode resolved = props == null ? null : engine.resolveNode(props.get("ReplicaRegions"));
        List<ReplicaRegion> replicas = new ArrayList<>();
        if (resolved != null) {
            resolved.forEach(replica -> replicas.add(new ReplicaRegion(JsonNodes.asText(replica.path("Region"), null),
                    JsonNodes.asText(replica.path("KmsKeyId"), null))));
        }
        return replicas;
    }

    /** The declared replicas that the secret does not have, or has with another key. */
    private static List<ReplicaRegion> missing(Secret secret, List<ReplicaRegion> desired) {
        List<Secret.ReplicaStatus> held = secret.getReplicationStatus() == null
                ? List.of() : secret.getReplicationStatus();
        return desired.stream().filter(replica -> held.stream().noneMatch(status ->
                status.region().equals(replica.region())
                        && Objects.equals(status.kmsKeyId(), replica.kmsKeyId()))).toList();
    }

    /** Requires the request that makes the {@code missing} replicas, one that both templates have among them. */
    private static void requireReplicas(StackResource r, Secret secret, List<ReplicaRegion> missing,
                                        ProvisionContext ctx) {
        if (missing.isEmpty()) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("SecretId", secret.getArn());
        ArrayNode added = request.putArray("AddReplicaRegions");
        ArrayNode removed = request.putArray("RemoveReplicaRegions");
        for (ReplicaRegion replica : missing) {
            added.addObject().put("Region", replica.region()).put("KmsKeyId", replica.kmsKeyId());
            removed.add(replica.region());
        }
        ctx.requireMove(r, "secretsmanager:ReplicateSecretToRegions", "secretsmanager:RemoveRegionsFromReplication",
                request);
    }

    /**
     * Adds the declared replicas the secret does not have, or has with another key, and deletes those of the Regions
     * the previous template declared and this one drops: a replica added outside the stack stays.
     */
    private void reconcileReplicas(Secret secret, List<ReplicaRegion> desired, ProvisionContext ctx) {
        List<Secret.ReplicaStatus> held = secret.getReplicationStatus() == null
                ? List.of() : List.copyOf(secret.getReplicationStatus());
        List<String> dropped = replicaRegions(ctx.priorEngine(), ctx.priorProperties()).stream()
                .map(ReplicaRegion::region)
                .filter(region -> desired.stream().noneMatch(replica -> replica.region().equals(region)))
                .filter(region -> held.stream().anyMatch(status -> status.region().equals(region)))
                .toList();
        List<ReplicaRegion> missing = missing(secret, desired);
        if (!missing.isEmpty()) {
            replicate(secret.getArn(), missing, ctx.region());
        }
        if (!dropped.isEmpty()) {
            secretsManagerService.removeRegionsFromReplication(secret.getArn(), dropped, ctx.region());
        }
    }

    /** Whoever runs the stack needs the permissions on the keys that the caller of ReplicateSecretToRegions does. */
    private void replicate(String arn, List<ReplicaRegion> replicas, String region) {
        secretKeys.replicateSecretToRegions(operationCaller.caller(region), arn, replicas, false, region);
    }

    /** The resolved {@code GenerateSecretString} object, or null when the template has none. */
    private static JsonNode generateSecretStringNode(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("GenerateSecretString")) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("GenerateSecretString"));
        return resolved == null || resolved.isNull() ? null : resolved;
    }

    /** Whether a name has the exact shape {@code generatePhysicalName} produces for this resource. */
    private static boolean isGeneratedName(String name, String stackName, String logicalId) {
        if (name == null || name.length() < GENERATED_NAME_SUFFIX_LENGTH + 1) {
            return false;
        }
        String suffix = name.substring(name.length() - GENERATED_NAME_SUFFIX_LENGTH);
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return false;
            }
        }
        String prefix = name.substring(0, name.length() - GENERATED_NAME_SUFFIX_LENGTH);
        String expected = stackName + "-" + logicalId + "-";
        return prefix.equals(expected) || (expected.startsWith(prefix) && prefix.endsWith("-"));
    }

    private Secret priorSecret(String priorPhysicalId, String region) {
        if (priorPhysicalId == null) {
            return null;
        }
        try {
            return secretsManagerService.describeSecret(priorPhysicalId, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Prior secret {0} is gone; creating it afresh", priorPhysicalId);
            return null;
        }
    }

    private void reconcileExisting(StackResource r, Secret prior, JsonNode props, String description, String kmsKeyId,
                                   Map<String, String> tags, JsonNode generate, String generateIdentity,
                                   ProvisionContext ctx) {
        String region = ctx.region();
        String arn = prior.getArn();
        // A KmsKeyId the previous template declared and this one drops goes back to the AWS managed key, which
        // UpdateSecret names with an empty string; one nobody declared, set outside the stack, stays.
        String kmsKey = kmsKeyId == null && ctx.previouslyDeclared("KmsKeyId") ? "" : kmsKeyId;
        // What the update does not change stays as the secret has it, a value it was rotated to above all.
        Predicate<String> left = property -> ctx.leaves(TYPE, props, property);
        if (!left.test("Description") || !left.test("KmsKeyId") || !left.test("Type")) {
            secretsManagerService.updateSecret(arn, left.test("Description") ? null : description,
                    left.test("KmsKeyId") ? null : kmsKey,
                    left.test("Type") ? null : ctx.resolveOptional(props, "Type"), region);
        }
        if (description == null && ctx.changes(TYPE, props).dropped().contains("Description")) {
            secretsManagerService.replaceSecretDescription(arn, null, region);
        }
        String secretString = ctx.resolveOptional(props, "SecretString");
        if (secretString != null && !left.test("SecretString") && !secretString.equals(currentValue(arn, region))) {
            putValue(r, arn, secretString, region);
        } else if (secretString == null && generate != null && !ctx.changesTagsAlone(r)
                && generateConfigChanged(generateIdentity, r.getAttributes().get(GENERATE_IDENTITY_ATTR))) {
            putValue(r, arn, generateSecretString(generate), region);
        }
        MovedTags.move(r, tags, ctx, arn, this::tagCalls);
    }

    private void putValue(StackResource r, String arn, String value, String region) {
        SecretVersion made = secretsManagerService.putSecretValue(arn, value, null, null, region, null);
        rememberForUndo(r, "madeVersion", MAPPER.valueToTree(made.getVersionId()));
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> tagMap(secretsManagerService.describeSecret(arn, region)),
                keys -> secretsManagerService.untagResource(arn, keys, region),
                tags -> secretsManagerService.tagResource(arn, tagList(tags), region));
    }

    /**
     * Whether the value has to be regenerated for {@code generate}. A record persisted before the
     * identity was tracked has none to compare against, and nothing in the current value shows
     * whether its prior template used {@code SecretString} or a different generation policy, so
     * it generates. Before this reconciliation every update of such a secret replaced it with a
     * newly generated value or failed outright, so no stored value was ever kept.
     */
    private static boolean generateConfigChanged(String generateIdentity, String priorGenerateIdentity) {
        return priorGenerateIdentity == null || !Objects.equals(generateIdentity, priorGenerateIdentity);
    }

    private String currentValue(String arn, String region) {
        try {
            return secretsManagerService.getSecretValue(arn, null, null, region).getSecretString();
        } catch (AwsException e) {
            // A secret with no current version yet has nothing to compare against.
            return null;
        }
    }

    private static List<Secret.Tag> tagList(Map<String, String> tags) {
        List<Secret.Tag> list = new ArrayList<>();
        tags.forEach((key, value) -> list.add(new Secret.Tag(key, value)));
        return list;
    }

    /**
     * Deletes the secret, at once when {@code withoutRecovery} is set and otherwise as DeleteSecret does
     * with the default recovery window; a secret that is already waiting out its window stays as it is.
     */
    private void deleteSecretSafe(String secretId, String region, boolean withoutRecovery) {
        try {
            // A secret that still has replicas cannot be deleted.
            Secret secret = secretsManagerService.describeSecret(secretId, region);
            if (!withoutRecovery && secret.getDeletedDate() != null) {
                return;
            }
            if (secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty()) {
                secretsManagerService.removeRegionsFromReplication(secretId, secret.getReplicationStatus().stream()
                        .map(Secret.ReplicaStatus::region).toList(), region);
            }
            secretsManagerService.deleteSecret(secretId, null, withoutRecovery, region);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Secret already gone, treating as deleted: {0}", secretId);
        }
    }

    /**
     * Resolves the secret value from CloudFormation properties.
     * SecretString and GenerateSecretString are mutually exclusive per AWS spec.
     * If GenerateSecretString is present, a random password is generated.
     * If SecretStringTemplate and GenerateStringKey are specified inside
     * GenerateSecretString, the generated password is embedded in the template JSON.
     */
    private String resolveSecretValue(JsonNode props, ProvisionContext ctx) {
        if (props == null) {
            return "{}";
        }

        // SecretString takes precedence when explicitly set
        String secretString = ctx.resolveOptional(props, "SecretString");
        JsonNode genNode = props.get("GenerateSecretString");

        if (secretString != null && genNode != null && !genNode.isNull()) {
            throw new AwsException("ValidationError",
                    "You can't specify both SecretString and GenerateSecretString", 400);
        }

        if (secretString != null) {
            return secretString;
        }

        if (genNode != null && !genNode.isNull()) {
            return generateSecretString(genNode);
        }

        return "{}";
    }

    private String generateSecretString(JsonNode genNode) {
        String password = RandomPasswordGenerator.generate(genNode);

        String template = null;
        String key = null;
        JsonNode templateNode = genNode.get("SecretStringTemplate");
        JsonNode keyNode = genNode.get("GenerateStringKey");

        if (templateNode != null && !templateNode.isNull()) {
            template = JsonNodes.asText(templateNode);
        }
        if (keyNode != null && !keyNode.isNull()) {
            key = JsonNodes.asText(keyNode);
        }

        if (template != null && key != null) {
            // Insert the generated password into the template JSON
            try {
                ObjectMapper mapper = JacksonConfig.jsonMapper();
                ObjectNode tree = (ObjectNode) mapper.readTree(template);
                tree.put(key, password);
                return mapper.writeValueAsString(tree);
            } catch (Exception e) {
                // If the template is not valid JSON, fall back to raw password
                LOG.warnv("Failed to parse SecretStringTemplate: {0}", e.getMessage());
                return password;
            }
        }

        return password;
    }
}
