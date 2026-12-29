package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.msk.MskScramSecretsService;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.model.ClusterSettings;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.ConfigurationRevision;
import io.floci.aws.services.msk.model.CreateClusterRequest;
import io.floci.aws.services.msk.model.CreateClusterV2Request;
import io.floci.aws.services.msk.model.MskConfiguration;
import io.floci.aws.services.msk.model.Serverless;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Provisions Amazon MSK clusters, configurations and the policy and SCRAM secrets of a cluster. A cluster is there once
 * it is {@code ACTIVE}, after its create and after every change of its settings, which its broker restarts for
 * ({@link MskService#changeSettings}).
 */
@ApplicationScoped
public class MskCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String CLUSTER = "AWS::MSK::Cluster";
    private static final String UPDATE_CONFIGURATION = "kafka:UpdateClusterConfiguration";
    private static final String SERVERLESS_CLUSTER = "AWS::MSK::ServerlessCluster";
    private static final String CONFIGURATION = "AWS::MSK::Configuration";
    private static final String SCRAM_SECRETS = "AWS::MSK::BatchScramSecret";
    private static final String CLUSTER_POLICY = "AWS::MSK::ClusterPolicy";

    private static final String ASSOCIATE = "kafka:BatchAssociateScramSecret";
    private static final String DISASSOCIATE = "kafka:BatchDisassociateScramSecret";

    private static final Duration STARTUP = Duration.ofMinutes(30);
    /** How many secrets one BatchAssociateScramSecret or BatchDisassociateScramSecret takes. */
    private static final int SECRETS_PER_REQUEST = 10;
    private static final ApiShapeConverter.Rules SHAPES = new ApiShapeConverter.Rules(
            Map.of("EBSStorageInfo", "ebsStorageInfo"), Set.of(), Set.of(), true);

    private final MskService msk;
    private final MskScramSecretsService scramSecrets;
    private final CfnResourceAccess access;
    private final CfnOperationCaller operationCaller;

    @Inject
    public MskCfnProvisioner(MskService msk, MskScramSecretsService scramSecrets, CfnResourceAccess access,
                             CfnOperationCaller operationCaller) {
        this.msk = msk;
        this.scramSecrets = scramSecrets;
        this.access = access;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLUSTER, SERVERLESS_CLUSTER, CONFIGURATION, SCRAM_SECRETS, CLUSTER_POLICY);
    }

    /** A secret the cluster has already needs no permission, and only the cluster says which it has. */
    @Override
    public boolean requiresItsRequests(String resourceType) {
        return SCRAM_SECRETS.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case CLUSTER -> cluster(r, props, values, tags, creates, ctx);
            case SERVERLESS_CLUSTER -> serverlessCluster(r, values, tags, creates);
            case CONFIGURATION -> configuration(r, values, creates, ctx);
            case SCRAM_SECRETS -> scramSecrets(r, values, creates, ctx);
            case CLUSTER_POLICY -> clusterPolicy(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void cluster(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                         boolean creates, ProvisionContext ctx) {
        if (creates) {
            CreateClusterRequest request = MAPPER.convertValue(shape(take(values, "ClusterName", "KafkaVersion",
                    "NumberOfBrokerNodes", "BrokerNodeGroupInfo", "EncryptionInfo", "ClientAuthentication",
                    "EnhancedMonitoring", "LoggingInfo", "ConfigurationInfo", "OpenMonitoring", "StorageMode",
                    "Rebalancing")), CreateClusterRequest.class);
            request.setTags(tags);
            create(CLUSTER, request.getClusterName(), "ConflictException", () -> r.setPhysicalId(
                    msk.createCluster(request, operationCaller.caller(ctx.region())).getClusterArn()));
            awaitActive(r.getPhysicalId());
        } else {
            String arn = r.getPhysicalId();
            // What the update does not change stays as the cluster has it: each group of settings has an action.
            JsonNode written = changedMembers(ctx.written(CLUSTER, props, values), "BrokerNodeGroupInfo", ctx);
            // UpdateClusterKafkaVersion gives a configuration with another version alone.
            if (written.has("ConfigurationInfo") && !written.has("KafkaVersion")) {
                ctx.requireUpdateCall(r, UPDATE_CONFIGURATION,
                        configured(arn, text(written.path("ConfigurationInfo"), "Arn")));
                ctx.undoneBy(r, UPDATE_CONFIGURATION, configured(arn,
                        msk.describeCluster(arn).getCurrentBrokerSoftwareInfo().getConfigurationArn()));
            }
            change(r, arn, tags, ctx, () -> converge(arn, changed(arn, written)));
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("CurrentVersion", msk.describeCluster(r.getPhysicalId()).getCurrentVersion());
    }

    private static JsonNode configured(String clusterArn, String configurationArn) {
        ObjectNode request = MAPPER.createObjectNode().put("ClusterArn", clusterArn);
        if (configurationArn != null) {
            request.putObject("configurationInfo").put("arn", configurationArn);
        }
        return request;
    }

    /** {@code values} with those members of the structure {@code name} that the previous template gave otherwise. */
    private static JsonNode changedMembers(JsonNode values, String name, ProvisionContext ctx) {
        if (!(values.path(name) instanceof ObjectNode now) || ctx.priorProperties() == null) {
            return values;
        }
        JsonNode before = CfnPropertyTypes.readValidated(CLUSTER, ctx.priorProperties(), ctx.priorEngine()).path(name);
        ObjectNode changed = now.deepCopy();
        before.properties().stream().filter(member -> member.getValue().equals(now.get(member.getKey())))
                .forEach(member -> changed.remove(member.getKey()));
        return ((ObjectNode) values.deepCopy()).set(name, changed);
    }

    /** What the cluster has, with what the template names in its place. */
    private ClusterSettings changed(String arn, JsonNode values) {
        ObjectNode settings = MAPPER.valueToTree(ClusterSettings.of(msk.describeCluster(arn)));
        settings.setAll(shape(take(values, "NumberOfBrokerNodes", "ClientAuthentication", "EnhancedMonitoring",
                "LoggingInfo", "OpenMonitoring", "StorageMode", "Rebalancing")));
        settings.withObjectProperty("brokerNodeGroupInfo").setAll(shape(structure(values, "BrokerNodeGroupInfo")));
        settings.withObjectProperty("encryptionInfo").withObjectProperty("encryptionInTransit")
                .setAll(shape(structure(values.path("EncryptionInfo"), "EncryptionInTransit")));
        ObjectNode software = settings.withObjectProperty("currentBrokerSoftwareInfo");
        if (values.hasNonNull("KafkaVersion")) {
            software.put("kafkaVersion", text(values, "KafkaVersion"));
        }
        JsonNode configuration = values.path("ConfigurationInfo");
        if (configuration.isObject()) {
            software.set("configurationArn", configuration.get("Arn"));
            software.set("configurationRevision", configuration.get("Revision"));
        }
        return MAPPER.convertValue(settings, ClusterSettings.class);
    }

    private void converge(String arn, ClusterSettings wanted) {
        boolean active = msk.describeCluster(arn).getState() == ClusterState.ACTIVE;
        JsonNode has = MAPPER.valueToTree(ClusterSettings.of(msk.describeCluster(arn)));
        if (!active || !has.equals(MAPPER.valueToTree(wanted))) {
            msk.changeSettings(arn, wanted);
            awaitActive(arn);
        }
    }

    private void awaitActive(String arn) {
        Instant deadline = Instant.now().plus(STARTUP);
        ClusterState state = msk.describeCluster(arn).getState();
        while (state != ClusterState.ACTIVE) {
            if (state == ClusterState.FAILED || Instant.now().isAfter(deadline)) {
                throw new AwsException("NotStabilized", "The cluster " + arn + " did not start: it is " + state + ".",
                        400);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the cluster " + arn, e);
            }
            state = msk.describeCluster(arn).getState();
        }
    }

    /** Every property of a serverless cluster replaces it, so there is nothing to change in place. */
    private void serverlessCluster(StackResource r, JsonNode values, Map<String, String> tags, boolean creates) {
        if (creates) {
            CreateClusterV2Request request = new CreateClusterV2Request();
            request.setClusterName(text(values, "ClusterName"));
            request.setTags(tags);
            request.setServerless(MAPPER.convertValue(shape(take(values, "VpcConfigs", "ClientAuthentication")),
                    Serverless.class));
            create(SERVERLESS_CLUSTER, request.getClusterName(), "ConflictException",
                    () -> r.setPhysicalId(msk.createCluster(request).getClusterArn()));
            awaitActive(r.getPhysicalId());
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
    }

    private void configuration(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        if (creates) {
            String name = text(values, "Name");
            create(CONFIGURATION, name, "ConflictException", () -> r.setPhysicalId(msk.createConfiguration(name,
                    text(values, "Description"), texts(values, "KafkaVersionsList"), text(values, "ServerProperties"))
                    .getArn()));
        } else {
            change(r, null, Map.of(), ctx, () -> revise(r.getPhysicalId(), values));
        }
        ConfigurationRevision latest = msk.describeConfiguration(r.getPhysicalId()).getLatestRevision();
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("LatestRevision.Revision", String.valueOf(latest.getRevision()));
        r.getAttributes().put("LatestRevision.CreationTime", latest.getCreationTime().toString());
        r.getAttributes().put("LatestRevision.Description", Objects.requireNonNullElse(latest.getDescription(), ""));
    }

    /** Appends a revision when the template has other properties or another description than the last one. */
    private void revise(String arn, JsonNode values) {
        MskConfiguration configuration = msk.describeConfiguration(arn);
        ConfigurationRevision latest = configuration.getLatestRevision();
        String description = Objects.requireNonNullElse(text(values, "Description"),
                Objects.requireNonNullElse(latest.getDescription(), ""));
        String properties = text(values, "ServerProperties");
        if (!properties.equals(configuration.getServerPropertiesByRevision().get(latest.getRevision()))
                || !description.equals(Objects.requireNonNullElse(latest.getDescription(), ""))) {
            msk.updateConfiguration(arn, description, properties);
        }
    }

    private void scramSecrets(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String cluster = text(values, "ClusterArn");
        List<String> wanted = texts(values, "SecretArnList");
        if (creates) {
            List<String> added = wanted == null ? List.of() : wanted;
            requireSecrets(r, ASSOCIATE, cluster, added, ctx);
            r.setPhysicalId(cluster);
            takeOver(r, null, Map.of(), ctx, () -> associate(cluster, added));
        } else if (wanted != null) {
            List<String> held = scramSecrets.associatedSecrets(cluster);
            requireSecrets(r, DISASSOCIATE, cluster, without(held, wanted), ctx);
            requireSecrets(r, ASSOCIATE, cluster, without(wanted, held), ctx);
            change(r, null, Map.of(), ctx, () -> secretsBecome(cluster, wanted));
        }
    }

    /** A policy the cluster has already, which the template did not give it, is not replaced. */
    private void clusterPolicy(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String cluster = text(values, "ClusterArn");
        String policy = values.path("Policy").toString();
        if (creates) {
            msk.putClusterPolicy(cluster, null, policy);
            r.setPhysicalId(cluster);
        } else {
            change(r, null, Map.of(), ctx, () -> msk.replaceClusterPolicy(cluster, policy));
        }
        r.getAttributes().put("CurrentVersion", msk.getClusterPolicy(cluster).getCurrentVersion());
    }

    /** The cluster may be any of the account, so its secrets need the permission of the direct call. */
    private static void requireSecrets(StackResource r, String operation, String cluster, List<String> secrets,
                                       ProvisionContext ctx) {
        if (!secrets.isEmpty()) {
            ctx.requireUpdateCall(r, operation, secretsRequest(cluster, secrets));
        }
    }

    /** The same for what a rollback or a delete changes. */
    private void requireSecrets(String operation, String cluster, List<String> secrets, String region) {
        if (!secrets.isEmpty()) {
            access.require(operation, secretsRequest(cluster, secrets), region);
        }
    }

    private static ObjectNode secretsRequest(String cluster, List<String> secrets) {
        ObjectNode request = MAPPER.createObjectNode().put("ClusterArn", cluster);
        secrets.forEach(request.putArray("secretArnList")::add);
        return request;
    }

    private static List<String> without(List<String> secrets, List<String> others) {
        return secrets.stream().distinct().filter(arn -> !others.contains(arn)).toList();
    }

    /** Takes away what is not {@code wanted} before anything is added, as two secrets can hold one user. */
    private void secretsBecome(String cluster, List<String> wanted) {
        inBatches(cluster, without(scramSecrets.associatedSecrets(cluster), wanted),
                scramSecrets::batchDisassociateScramSecret);
        associate(cluster, wanted);
    }

    private void associate(String cluster, List<String> wanted) {
        inBatches(cluster, without(wanted, scramSecrets.associatedSecrets(cluster)),
                scramSecrets::batchAssociateScramSecret);
    }

    private static void inBatches(String cluster, List<String> secrets,
                                  BiFunction<String, List<String>, List<Map<String, String>>> request) {
        for (int from = 0; from < secrets.size(); from += SECRETS_PER_REQUEST) {
            List<Map<String, String>> unprocessed = request.apply(cluster,
                    secrets.subList(from, Math.min(from + SECRETS_PER_REQUEST, secrets.size())));
            if (!unprocessed.isEmpty()) {
                Map<String, String> first = unprocessed.getFirst();
                throw new AwsException(first.get("errorCode"),
                        first.get("secretArn") + ": " + first.get("errorMessage"), 400);
            }
        }
    }

    /** {@code values} with the names the API has for its members. */
    private static ObjectNode shape(JsonNode values) {
        return (ObjectNode) ApiShapeConverter.convert(values, SHAPES);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case CLUSTER -> ClusterSettings.of(msk.describeCluster(physicalId));
            case CONFIGURATION -> msk.describeConfiguration(physicalId);
            case CLUSTER_POLICY -> msk.getClusterPolicy(physicalId);
            default -> scramSecrets.associatedSecrets(physicalId);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case CLUSTER -> converge(physicalId, MAPPER.convertValue(held, ClusterSettings.class));
            case CONFIGURATION -> msk.restoreConfiguration(MAPPER.convertValue(held, MskConfiguration.class));
            case CLUSTER_POLICY -> msk.replaceClusterPolicy(physicalId, text(held, "policy"));
            default -> {
                List<String> before = held.valueStream().map(JsonNode::stringValue).toList();
                List<String> now = scramSecrets.associatedSecrets(physicalId);
                requireSecrets(DISASSOCIATE, physicalId, without(now, before), region);
                requireSecrets(ASSOCIATE, physicalId, without(before, now), region);
                secretsBecome(physicalId, before);
            }
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return msk.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        msk.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        msk.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (CONFIGURATION.equals(resourceType)) {
            // The API answers a configuration that is gone with an error it has for other things, too.
            if (msk.hasConfiguration(physicalId)) {
                msk.deleteConfiguration(physicalId);
            }
            return;
        }
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (SCRAM_SECRETS.equals(resourceType)) {
                requireSecrets(DISASSOCIATE, physicalId, scramSecrets.associatedSecrets(physicalId), region);
                secretsBecome(physicalId, List.of());
            } else if (CLUSTER_POLICY.equals(resourceType)) {
                msk.deleteClusterPolicy(physicalId);
            } else {
                msk.deleteCluster(physicalId);
            }
        }, "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
