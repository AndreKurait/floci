package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.redshift.RedshiftKeyAccess;
import io.floci.aws.services.redshift.RedshiftResourcePolicies;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService.NamespaceUpdateSnapshot;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessSharedSnapshots;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessSnapshotCopyService;
import io.floci.aws.services.redshiftserverless.WorkgroupSettings;
import io.floci.aws.services.redshiftserverless.model.ConfigParameter;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.redshiftserverless.model.PricePerformanceTarget;
import io.floci.aws.services.redshiftserverless.model.SnapshotCopyConfiguration;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import static io.floci.aws.services.cloudformation.provisioners.CfnRollback.REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR;

/**
 * Provisions {@code AWS::RedshiftServerless::Namespace} and {@code AWS::RedshiftServerless::Workgroup}.
 * Both types use their name as the physical id, which is what {@code Ref} returns.
 *
 * <p>The CloudFormation engine treats {@code NamespaceName} as create-only for namespaces.
 * For workgroups, the create-only properties are {@code WorkgroupName} and {@code NamespaceName}.
 * An unnamed resource keeps its generated name on in-place updates and
 * gets a new name on replacement. In-place namespace updates snapshot the prior state for rollback.
 *
 * <p>The registry schema declares every read-only attribute under a nested pointer
 * ({@code /properties/Namespace/NamespaceArn}), so {@code Fn::GetAtt} takes the dotted form
 * ({@code Namespace.NamespaceArn}, {@code Workgroup.Endpoint.Address}) and each is set under that
 * exact key. An update carries the prior attributes forward, so attributes absent from the live
 * resource must be removed.
 */
@ApplicationScoped
public class RedshiftServerlessCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(RedshiftServerlessCfnProvisioner.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            // Jackson 2 found the parameter-names module on the classpath.
            .enable(MapperFeature.DETECT_PARAMETER_NAMES)
            .build();
    private static final String NAMESPACE = "AWS::RedshiftServerless::Namespace";
    private static final String WORKGROUP = "AWS::RedshiftServerless::Workgroup";
    private static final String CREATE_COPY = "redshift-serverless:CreateSnapshotCopyConfiguration";
    private static final String UPDATE_COPY = "redshift-serverless:UpdateSnapshotCopyConfiguration";
    private static final String DELETE_COPY = "redshift-serverless:DeleteSnapshotCopyConfiguration";
    /** The properties that an update changes without UpdateNamespace: the final snapshot is the delete's. */
    private static final String[] NAMESPACE_NOT_UPDATED = {"FinalSnapshotName", "FinalSnapshotRetentionPeriod",
            "NamespaceResourcePolicy", "SnapshotCopyConfigurations", "Tags"};
    /** The properties that an update changes without UpdateWorkgroup: a snapshot is restored by a call of its own. */
    private static final String[] WORKGROUP_NOT_UPDATED = {"RecoveryPointId", "SnapshotArn", "SnapshotName",
            "SnapshotOwnerAccount", "Tags"};
    private static final int NAME_MAX_LENGTH = 64;
    private static final List<String> UNSUPPORTED_WORKGROUP_PROPERTIES = List.of("RecoveryPointId");

    /** The final snapshot a namespace takes when it is deleted, kept for the delete, which only has the resource. */
    static final String FINAL_SNAPSHOT_ATTR = "__FlociRedshiftServerlessFinalSnapshot";

    /** The snapshot the workgroup's namespace was last restored from, which an update compares the template's with. */
    static final String RESTORED_FROM_ATTR = "__FlociRedshiftServerlessRestoredFrom";

    private final RedshiftServerlessService service;
    private final CfnOperationCaller operationCaller;
    private final RedshiftServerlessSnapshotCopyService snapshotCopies;
    private final RedshiftResourcePolicies resourcePolicies;
    private final RedshiftServerlessSharedSnapshots sharedSnapshots;
    private final RedshiftKeyAccess keyAccess;

    @Inject
    public RedshiftServerlessCfnProvisioner(RedshiftServerlessService service, CfnOperationCaller operationCaller,
                                            RedshiftServerlessSnapshotCopyService snapshotCopies,
                                            RedshiftResourcePolicies resourcePolicies,
                                            RedshiftServerlessSharedSnapshots sharedSnapshots,
                                            RedshiftKeyAccess keyAccess) {
        this.service = service;
        this.operationCaller = operationCaller;
        this.snapshotCopies = snapshotCopies;
        this.resourcePolicies = resourcePolicies;
        this.sharedSnapshots = sharedSnapshots;
        this.keyAccess = keyAccess;
    }

    /** One snapshot copy configuration as a template or the service states it. */
    private record CopyTarget(String destinationRegion, String destinationKmsKeyId, Integer retention) {}

    /**
     * What brings a namespace's snapshot copy configurations to the template's: a new retention for the one
     * {@code changed}, or those {@code removed} deleted and {@code made} created. AWS lets an update change the
     * retention alone. A null {@code changed} or {@code made} is for none.
     */
    private record CopyChange(SnapshotCopyConfiguration changed, List<SnapshotCopyConfiguration> removed,
                              CopyTarget made) {
        static CopyChange of(List<SnapshotCopyConfiguration> current, CopyTarget target) {
            SnapshotCopyConfiguration existing = current.isEmpty() ? null : current.getFirst();
            if (target != null && existing != null
                    && target.destinationRegion().equals(existing.getDestinationRegion())
                    && Objects.equals(target.destinationKmsKeyId(), existing.getDestinationKmsKeyId())) {
                if (Objects.equals(target.retention(), existing.getSnapshotRetentionPeriod())) {
                    return new CopyChange(null, List.of(), null);
                }
                if (target.retention() != null) {
                    return new CopyChange(existing, List.of(), null);
                }
            }
            return new CopyChange(null, current, target);
        }
    }

    /** The snapshot a template restores a workgroup's namespace from, and the account that owns it when not the caller's. */
    private record RestoreSource(String snapshotName, String ownerAccount) {
        String identity() {
            return (ownerAccount == null ? "" : ownerAccount) + "/" + snapshotName;
        }
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(NAMESPACE, WORKGROUP);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(NAMESPACE, Set.of("Namespace.IamRoles", "Namespace.LogExports"),
                WORKGROUP, Set.of("Workgroup.SecurityGroupIds", "Workgroup.SubnetIds"));
    }

    @Override
    public Map<String, Set<String>> jsonAttributes() {
        return Map.of(WORKGROUP, Set.of("Workgroup.ConfigParameters"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        boolean priorIsStub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        NamedChange change = switch (r.getResourceType()) {
            case NAMESPACE -> provisionNamespace(r, props, ctx, priorIsStub);
            case WORKGROUP -> provisionWorkgroup(r, props, ctx, priorIsStub);
            default -> throw new IllegalStateException(
                    "RedshiftServerlessCfnProvisioner cannot provision " + r.getResourceType());
        };
        ReplacementCleanup.record(r, ctx, attributesBefore, change.replaces());
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (NAMESPACE.equals(resource.getResourceType())) {
            JsonNode finalSnapshot = finalSnapshotOf(resource);
            String name = finalSnapshot.path("name").isString() ? finalSnapshot.path("name").stringValue(null) : null;
            Integer retention = finalSnapshot.path("retention").isNumber()
                    ? Integer.valueOf(finalSnapshot.path("retention").asInt()) : null;
            CfnDeletes.safeDelete("Redshift Serverless namespace", resource.getPhysicalId(),
                    () -> service.deleteNamespace(resource.getPhysicalId(), region, operationCaller.caller(region),
                            name, retention), "ResourceNotFoundException");
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    private static JsonNode finalSnapshotOf(StackResource resource) {
        String raw = resource.getAttributes() == null ? null : resource.getAttributes().get(FINAL_SNAPSHOT_ATTR);
        if (raw == null) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(raw);
        } catch (JacksonException e) {
            LOG.warnv(e, "The final snapshot of namespace {0} is unreadable and is skipped", resource.getPhysicalId());
            return MAPPER.createObjectNode();
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case NAMESPACE -> CfnDeletes.safeDelete("Redshift Serverless namespace", physicalId,
                    () -> service.deleteNamespace(physicalId, region, operationCaller.caller(region)),
                    "ResourceNotFoundException");
            case WORKGROUP -> CfnDeletes.safeDelete("Redshift Serverless workgroup", physicalId,
                    () -> service.deleteWorkgroup(physicalId, region), "ResourceNotFoundException");
            default -> throw new IllegalStateException(
                    "RedshiftServerlessCfnProvisioner cannot delete " + resourceType);
        }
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
        if (resource.getAttributes().containsKey(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR)
                && !ReplacementCleanup.hasReplacement(resource)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR, before -> {
            String name = CfnRollback.snapshotText(before.path("state").path("namespace"), "namespaceName");
            String region = CfnRollback.snapshotText(before, "region");
            before.set("state", MAPPER.valueToTree(service.snapshotNamespaceUpdate(name, region)));
            return before.set("snapshotCopies", copiesAsJson(currentCopies(name, region)));
        });
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
        if (raw != null) {
            try {
                JsonNode snapshot = MAPPER.readTree(raw);
                if (CfnRollback.takeTagsAlone(snapshot)) {
                    MovedTags.restore(resource, this::tagCalls);
                    resource.getAttributes().remove(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
                    return true;
                }
                String region = JsonNodes.asText(snapshot.path("region"));
                NamespaceUpdateSnapshot state = MAPPER.treeToValue(snapshot.path("state"), NamespaceUpdateSnapshot.class);
                service.restoreNamespaceUpdate(state, region);
                if (snapshot.has("snapshotCopies")) {
                    restoreCopies(state.namespace().getNamespaceName(), snapshot.path("snapshotCopies"), region);
                }
                resource.getAttributes().clear();
                snapshot.path("attributes").properties().iterator().forEachRemaining(entry ->
                        resource.getAttributes().put(entry.getKey(), JsonNodes.asText(entry.getValue())));
                return true;
            } catch (JacksonException e) {
                throw new IllegalStateException("Could not read the Redshift Serverless namespace update snapshot", e);
            }
        }
        return ReplacementCleanup.rollback(resource, this::delete) || MovedTags.restore(resource, this::tagCalls);
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> service.storedTags(arn), keys -> service.untagResource(arn, keys, region),
                tags -> service.tagResource(arn, tags, region));
    }

    private NamedChange provisionNamespace(StackResource r, JsonNode props, ProvisionContext ctx, boolean priorIsStub) {
        NamedChange change = ctx.changes(NAMESPACE, props, ctx.resolveOptional(props, "NamespaceName"),
                r.getLogicalId(), NAME_MAX_LENGTH, true, UnaryOperator.identity(), priorIsStub);
        String name = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces() && !priorIsStub;
        String adminUsername = ctx.resolveOptional(props, "AdminUsername");
        String adminUserPassword = ctx.resolveOptional(props, "AdminUserPassword");
        String manageAdminPasswordProperty = ctx.resolveOptional(props, "ManageAdminPassword");
        Boolean manageAdminPassword = manageAdminPasswordProperty == null
                ? null : Boolean.parseBoolean(manageAdminPasswordProperty);
        String adminPasswordSecretKmsKeyId = ctx.resolveOptional(props, "AdminPasswordSecretKmsKeyId");
        String kmsKeyId = ctx.resolveOptional(props, "KmsKeyId");
        String defaultIamRoleArn = ctx.resolveOptional(props, "DefaultIamRoleArn");
        List<String> iamRoles = ctx.resolveStringList(props, "IamRoles");
        List<String> logExports = ctx.resolveStringList(props, "LogExports");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<CopyTarget> copyTargets = copyTargets(props, ctx);
        String finalSnapshotName = ctx.resolveOptional(props, "FinalSnapshotName");
        Integer finalSnapshotRetention = integer(props, "FinalSnapshotRetentionPeriod", ctx);
        String resourcePolicy = namespaceResourcePolicy(props, ctx);
        if (!inPlace || !ctx.leaves(NAMESPACE, props, "KmsKeyId")) {
            keyAccess.requireForNamespace(inPlace ? "UpdateNamespace" : "CreateNamespace",
                    operationCaller.caller(ctx.region()), kmsKeyId, ctx.region());
        }

        Namespace namespace;
        if (inPlace) {
            String dbName = ctx.resolveOptional(props, "DbName");
            String currentDbName = service.getNamespace(name, ctx.region()).getDbName();
            if (dbName != null && !dbName.equals(currentDbName)) {
                throw new AwsException("ValidationException",
                        "DbName cannot be changed in place; it is fixed when the namespace is created, so "
                                + "remove the namespace from the template and add it back",
                        400);
            }
            if (!ctx.leaves(NAMESPACE, props, "SnapshotCopyConfigurations")) {
                requireCopies(r, name, copyTargets, ctx);
            }
            Map<String, String> held = new HashMap<>(r.getAttributes());
            held.remove(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            CfnRollback.noteTagsAlone(snapshot, r, ctx);
            snapshot.set("attributes", MAPPER.valueToTree(held));
            snapshot.set("state", MAPPER.valueToTree(service.snapshotNamespaceUpdate(name, ctx.region())));
            snapshot.set("snapshotCopies", copiesAsJson(currentCopies(name, ctx.region())));
            r.getAttributes().put(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            // Each has actions of its own, so what the update leaves is not written.
            namespace = ctx.leavesAllBut(NAMESPACE, props, NAMESPACE_NOT_UPDATED)
                    ? service.getNamespace(name, ctx.region())
                    : service.reconcileNamespace(name, adminUsername, adminUserPassword, kmsKeyId,
                            defaultIamRoleArn, iamRoles, logExports, Boolean.TRUE.equals(manageAdminPassword),
                            adminPasswordSecretKmsKeyId, ctx.region(), operationCaller.caller(ctx.region()));
            MovedTags.move(r, tags, ctx, namespace.getNamespaceArn(), this::tagCalls);
            if (!ctx.leaves(NAMESPACE, props, "SnapshotCopyConfigurations")) {
                reconcileCopies(name, copyTargets, ctx.region());
            }
            if (!ctx.leaves(NAMESPACE, props, "NamespaceResourcePolicy")) {
                putResourcePolicy(namespace, resourcePolicy);
            }
        } else {
            Namespace made = service.createNamespace(name, adminUsername, adminUserPassword,
                    ctx.resolveOptional(props, "DbName"), kmsKeyId, defaultIamRoleArn, iamRoles, logExports,
                    tags, manageAdminPassword, adminPasswordSecretKmsKeyId, ctx.region(),
                    operationCaller.caller(ctx.region()));
            try {
                service.requireCreated(made, ctx.region());
                reconcileCopies(name, copyTargets, ctx.region());
                putResourcePolicy(made, resourcePolicy);
                service.requireCreated(made, ctx.region());
            } catch (RuntimeException failure) {
                CfnRollback.removeCreated(r, ctx, name, failure, () -> service.hasGone(made, ctx.region()),
                        () -> service.deleteCreated(made, ctx.region(), operationCaller.caller(ctx.region())));
                throw failure;
            }
            namespace = made;
            r.getAttributes().remove(REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR);
        }

        r.setPhysicalId(name);
        if (finalSnapshotName != null && !finalSnapshotName.isBlank()) {
            ObjectNode finalSnapshot = MAPPER.createObjectNode().put("name", finalSnapshotName);
            if (finalSnapshotRetention != null) {
                finalSnapshot.put("retention", finalSnapshotRetention);
            }
            r.getAttributes().put(FINAL_SNAPSHOT_ATTR, finalSnapshot.toString());
        } else {
            r.getAttributes().remove(FINAL_SNAPSHOT_ATTR);
        }
        r.getAttributes().put("Namespace.NamespaceName", namespace.getNamespaceName());
        r.getAttributes().put("Namespace.NamespaceId", namespace.getNamespaceId());
        r.getAttributes().put("Namespace.NamespaceArn", namespace.getNamespaceArn());
        r.getAttributes().put("Namespace.DbName", namespace.getDbName());
        r.getAttributes().put("Namespace.KmsKeyId", namespace.getKmsKeyId());
        r.getAttributes().put("Namespace.Status", namespace.getStatus());
        r.getAttributes().put("Namespace.CreationDate", namespace.getCreationDate().toString());
        r.getAttributes().put("Namespace.IamRoles", String.join(",", namespace.getIamRoles()));
        r.getAttributes().put("Namespace.LogExports", String.join(",", namespace.getLogExports()));
        if (namespace.getAdminUsername() != null) {
            r.getAttributes().put("Namespace.AdminUsername", namespace.getAdminUsername());
        } else {
            r.getAttributes().remove("Namespace.AdminUsername");
        }
        if (namespace.getDefaultIamRoleArn() != null) {
            r.getAttributes().put("Namespace.DefaultIamRoleArn", namespace.getDefaultIamRoleArn());
        } else {
            r.getAttributes().remove("Namespace.DefaultIamRoleArn");
        }
        return change;
    }

    /**
     * The template's snapshot copy configuration, or null when it declares none. AWS allows one per
     * namespace and gives the list no other meaning, so a second entry is refused here rather than
     * left to fail on create.
     */
    private List<CopyTarget> copyTargets(JsonNode props, ProvisionContext ctx) {
        JsonNode declared = props == null ? null : ctx.engine().resolveNode(props.get("SnapshotCopyConfigurations"));
        if (declared == null || !declared.isArray()) {
            return null;
        }
        if (declared.size() > 1) {
            throw new AwsException("ValidationException",
                    "SnapshotCopyConfigurations takes at most one item, got " + declared.size(), 400);
        }
        List<CopyTarget> targets = new ArrayList<>();
        for (JsonNode entry : declared) {
            String destinationRegion = ctx.engine().resolve(entry.path("DestinationRegion"));
            if (destinationRegion == null || destinationRegion.isBlank()) {
                throw new AwsException("ValidationException",
                        "SnapshotCopyConfigurations requires a DestinationRegion", 400);
            }
            String kmsKeyId = ctx.engine().resolve(entry.path("DestinationKmsKeyId"));
            String retention = ctx.engine().resolve(entry.path("SnapshotRetentionPeriod"));
            targets.add(new CopyTarget(destinationRegion.trim(), kmsKeyId == null || kmsKeyId.isBlank() ? null : kmsKeyId,
                    retention == null || retention.isBlank() ? null : integerOf("SnapshotRetentionPeriod", retention)));
        }
        return targets;
    }

    private static Integer integerOf(String name, String value) {
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationException", name + " must be an integer, got: " + value, 400);
        }
    }

    private static ArrayNode copiesAsJson(List<SnapshotCopyConfiguration> copies) {
        ArrayNode saved = MAPPER.createArrayNode();
        for (SnapshotCopyConfiguration copy : copies) {
            ObjectNode entry = saved.addObject().put("destinationRegion", copy.getDestinationRegion());
            if (copy.getDestinationKmsKeyId() != null) {
                entry.put("destinationKmsKeyId", copy.getDestinationKmsKeyId());
            }
            if (copy.getSnapshotRetentionPeriod() != null) {
                entry.put("snapshotRetentionPeriod", copy.getSnapshotRetentionPeriod());
            }
        }
        return saved;
    }

    private List<SnapshotCopyConfiguration> currentCopies(String namespaceName, String region) {
        return snapshotCopies.listSnapshotCopyConfigurations(namespaceName, region, null, null).items();
    }

    /**
     * Drives the namespace's one snapshot copy configuration to the template's. A destination or key
     * change is a delete and a create, since AWS lets an update change only the retention. Null means
     * the template does not mention the property, which leaves what is stored.
     */
    private void reconcileCopies(String namespaceName, List<CopyTarget> desired, String region) {
        if (desired == null) {
            return;
        }
        CopyTarget target = desired.isEmpty() ? null : desired.getFirst();
        CopyChange change = CopyChange.of(currentCopies(namespaceName, region), target);
        if (change.changed() != null) {
            snapshotCopies.updateSnapshotCopyConfiguration(change.changed().getSnapshotCopyConfigurationId(),
                    target.retention(), region);
        }
        for (SnapshotCopyConfiguration existing : change.removed()) {
            snapshotCopies.deleteSnapshotCopyConfiguration(existing.getSnapshotCopyConfigurationId(), region);
        }
        if (change.made() != null) {
            snapshotCopies.createSnapshotCopyConfiguration(namespaceName, target.destinationRegion(),
                    target.destinationKmsKeyId(), target.retention(), region);
        }
    }

    /** Requires the requests that {@link #reconcileCopies} makes, each as what the namespace has asks for it. */
    private void requireCopies(StackResource r, String namespaceName, List<CopyTarget> desired, ProvisionContext ctx) {
        if (desired == null) {
            return;
        }
        CopyChange change = CopyChange.of(currentCopies(namespaceName, ctx.region()),
                desired.isEmpty() ? null : desired.getFirst());
        if (change.changed() != null) {
            ctx.requireMove(r, UPDATE_COPY, UPDATE_COPY, copyRequest(change.changed()));
        }
        ObjectNode creates = MAPPER.createObjectNode().put("namespaceName", namespaceName);
        change.removed().forEach(existing -> {
            ctx.requireUpdateCall(r, DELETE_COPY, copyRequest(existing));
            ctx.undoneBy(r, CREATE_COPY, creates);
        });
        if (change.made() != null) {
            ctx.requireUpdateCall(r, CREATE_COPY, creates);
            // The one it makes has no ID yet, and the request names nothing else.
            ctx.undoneBy(r, DELETE_COPY, MAPPER.createObjectNode());
        }
    }

    private static JsonNode copyRequest(SnapshotCopyConfiguration copy) {
        return MAPPER.createObjectNode().put("snapshotCopyConfigurationId", copy.getSnapshotCopyConfigurationId());
    }

    /** Puts the saved snapshot copy configurations back after a failed update. */
    private void restoreCopies(String namespaceName, JsonNode saved, String region) {
        List<SnapshotCopyConfiguration> current = currentCopies(namespaceName, region);
        if (copiesAsJson(current).equals(saved)) {
            return;
        }
        for (SnapshotCopyConfiguration existing : current) {
            snapshotCopies.deleteSnapshotCopyConfiguration(existing.getSnapshotCopyConfigurationId(), region);
        }
        for (JsonNode entry : saved) {
            Integer retention = entry.path("snapshotRetentionPeriod").isNumber()
                    ? Integer.valueOf(entry.path("snapshotRetentionPeriod").asInt()) : null;
            String kmsKeyId = JsonNodes.asText(entry.path("destinationKmsKeyId"), null);
            snapshotCopies.createSnapshotCopyConfiguration(namespaceName,
                    JsonNodes.asText(entry.path("destinationRegion")), kmsKeyId, retention, region);
        }
    }

    private static String namespaceResourcePolicy(JsonNode props, ProvisionContext ctx) {
        JsonNode policy = props == null ? null : props.get("NamespaceResourcePolicy");
        if (policy == null || policy.isNull()) {
            return null;
        }
        String document = ctx.engine().resolveJsonAttribute(policy);
        return document == null || document.isBlank() ? null : document;
    }

    private void putResourcePolicy(Namespace namespace, String document) {
        if (document != null) {
            resourcePolicies.put(namespace.getNamespaceArn(), document);
        }
    }

    /** A namespace this create made is removed again when a setting that follows it fails. */
    private NamedChange provisionWorkgroup(StackResource r, JsonNode props, ProvisionContext ctx, boolean priorIsStub) {
        for (String unsupported : UNSUPPORTED_WORKGROUP_PROPERTIES) {
            if (ctx.resolveOptional(props, unsupported) != null) {
                LOG.warnv("{0} is not supported on AWS::RedshiftServerless::Workgroup {1}; restoring from a "
                        + "recovery point is not emulated and the property is ignored", unsupported, r.getLogicalId());
            }
        }
        NamedChange change = ctx.changes(WORKGROUP, props, ctx.resolveOptional(props, "WorkgroupName"),
                r.getLogicalId(), NAME_MAX_LENGTH, true, UnaryOperator.identity(), priorIsStub);
        String name = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces() && !priorIsStub;
        String namespaceName = ctx.resolveOptional(props, "NamespaceName");
        WorkgroupSettings settings = settings(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        RestoreSource restoreSource = restoreSource(props, ctx);
        boolean restores = restoreSource != null
                && (!inPlace || !restoreSource.identity().equals(r.getAttributes().get(RESTORED_FROM_ATTR)));
        if (restores) {
            requireSharedWithCaller(restoreSource, ctx.region());
        }

        Workgroup workgroup;
        if (inPlace) {
            workgroup = ctx.leavesAllBut(WORKGROUP, props, WORKGROUP_NOT_UPDATED)
                    ? service.getWorkgroup(name, ctx.region())
                    : service.updateWorkgroup(name, settings, ctx.region());
            if (!restores && ctx.changesTagsAlone(r)) {
                // The only update of a workgroup whose rollback puts everything back.
                MovedTags.move(r, tags, ctx, workgroup.getWorkgroupArn(), this::tagCalls);
            } else {
                MovedTags.moveForGood(r, tags, ctx, workgroup.getWorkgroupArn(), this::tagCalls);
            }
        } else {
            workgroup = service.createWorkgroup(name, namespaceName, settings, tags, ctx.region());
        }
        if (restores) {
            restoreNamespace(r, ctx, workgroup, restoreSource, !inPlace);
        }

        r.setPhysicalId(name);
        if (restoreSource != null) {
            r.getAttributes().put(RESTORED_FROM_ATTR, restoreSource.identity());
        } else {
            r.getAttributes().remove(RESTORED_FROM_ATTR);
        }
        r.getAttributes().put("Workgroup.WorkgroupName", workgroup.getWorkgroupName());
        r.getAttributes().put("Workgroup.WorkgroupId", workgroup.getWorkgroupId());
        r.getAttributes().put("Workgroup.WorkgroupArn", workgroup.getWorkgroupArn());
        r.getAttributes().put("Workgroup.NamespaceName", workgroup.getNamespaceName());
        r.getAttributes().put("Workgroup.Status", workgroup.getStatus());
        r.getAttributes().put("Workgroup.BaseCapacity", String.valueOf(workgroup.getBaseCapacity()));
        r.getAttributes().put("Workgroup.EnhancedVpcRouting", String.valueOf(workgroup.isEnhancedVpcRouting()));
        r.getAttributes().put("Workgroup.PubliclyAccessible", String.valueOf(workgroup.isPubliclyAccessible()));
        r.getAttributes().put("Workgroup.TrackName", workgroup.getTrackName());
        r.getAttributes().put("Workgroup.CreationDate", workgroup.getCreationDate().toString());
        r.getAttributes().put("Workgroup.SecurityGroupIds", String.join(",", workgroup.getSecurityGroupIds()));
        r.getAttributes().put("Workgroup.SubnetIds", String.join(",", workgroup.getSubnetIds()));
        r.getAttributes().put("Workgroup.ConfigParameters", configParametersJson(workgroup.getConfigParameters()));
        r.getAttributes().put("Workgroup.Endpoint.Address", workgroup.getEndpoint().getAddress());
        r.getAttributes().put("Workgroup.Endpoint.Port", String.valueOf(workgroup.getEndpoint().getPort()));
        if (workgroup.getMaxCapacity() != null) {
            r.getAttributes().put("Workgroup.MaxCapacity", String.valueOf(workgroup.getMaxCapacity()));
        } else {
            r.getAttributes().remove("Workgroup.MaxCapacity");
        }
        return change;
    }

    /**
     * The snapshot the template restores from: {@code SnapshotName}, or the name {@code SnapshotArn} carries.
     * A property pair AWS refuses is refused before anything is created.
     */
    private RestoreSource restoreSource(JsonNode props, ProvisionContext ctx) {
        String snapshotName = ctx.resolveOptional(props, "SnapshotName");
        String snapshotArn = ctx.resolveOptional(props, "SnapshotArn");
        String ownerAccount = ctx.resolveOptional(props, "SnapshotOwnerAccount");
        boolean named = snapshotName != null && !snapshotName.isBlank();
        boolean arned = snapshotArn != null && !snapshotArn.isBlank();
        if (named && arned) {
            throw new AwsException("ValidationException", "SnapshotName and SnapshotArn cannot both be specified.", 400);
        }
        if (!named && !arned) {
            return null;
        }
        String owner = ownerAccount == null || ownerAccount.isBlank() ? null : ownerAccount;
        if (named) {
            return new RestoreSource(snapshotName, owner);
        }
        String nameInArn = service.isOtherAccount(owner)
                ? service.snapshotNameFromArn(snapshotArn, ctx.region(), owner, "SnapshotArn")
                : service.snapshotNameFromArn(snapshotArn, ctx.region(), "SnapshotArn");
        return new RestoreSource(nameInArn, owner);
    }

    /** Another account's snapshot is restored only when its policy shares it with the caller, as for reading it. */
    private void requireSharedWithCaller(RestoreSource source, String region) {
        if (!service.isOtherAccount(source.ownerAccount())) {
            return;
        }
        boolean shared = service.findSnapshotOfAccount(source.ownerAccount(), source.snapshotName(), region)
                .map(snapshot -> !sharedSnapshots.readable(source.ownerAccount(), List.of(snapshot), region).isEmpty())
                .orElse(false);
        if (!shared) {
            throw new AwsException("ResourceNotFoundException",
                    "The snapshot " + source.snapshotName() + " was not found.", 400);
        }
    }

    /**
     * Restores the workgroup's namespace from the snapshot. A workgroup this create made is removed again when the
     * restore is refused. The restore replaces the database contents, so a rolled-back update does not undo it.
     */
    private void restoreNamespace(StackResource r, ProvisionContext ctx, Workgroup workgroup, RestoreSource source,
                                  boolean fresh) {
        String region = ctx.region();
        if (!fresh) {
            restoreFrom(source, workgroup, region);
            return;
        }
        try {
            service.restoreCreated(workgroup, region, () -> restoreFrom(source, workgroup, region));
        } catch (RuntimeException e) {
            CfnRollback.removeCreated(r, ctx, workgroup.getWorkgroupName(), e,
                    () -> service.hasGone(workgroup, region), () -> service.deleteCreated(workgroup, region));
            throw e;
        }
    }

    private void restoreFrom(RestoreSource source, Workgroup workgroup, String region) {
        String namespaceName = workgroup.getNamespaceName();
        String workgroupName = workgroup.getWorkgroupName();
        if (service.isOtherAccount(source.ownerAccount())) {
            service.restoreFromSharedSnapshot(namespaceName, workgroupName, source.snapshotName(),
                    source.ownerAccount(), null, null, region, operationCaller.caller(region));
        } else {
            service.restoreFromSnapshot(namespaceName, workgroupName, source.snapshotName(),
                    source.ownerAccount(), null, null, region, operationCaller.caller(region));
        }
    }

    private static String configParametersJson(List<ConfigParameter> parameters) {
        ArrayNode array = MAPPER.createArrayNode();
        for (ConfigParameter parameter : parameters) {
            array.addObject()
                    .put("ParameterKey", parameter.getParameterKey())
                    .put("ParameterValue", parameter.getParameterValue());
        }
        return array.toString();
    }

    private static JsonNode parseConfigParametersAttribute(String text) {
        try {
            JsonNode parsed = MAPPER.readTree(text);
            if (parsed != null && parsed.isArray()) {
                return parsed;
            }
        } catch (JacksonException e) {
            LOG.debugv(e, "ConfigParameters is not valid JSON: {0}", text);
        }
        throw new AwsException("ValidationException",
                "ConfigParameters must be a list of ParameterKey/ParameterValue pairs, got: " + text, 400);
    }

    /**
     * CloudFormation drives a resource to the template, so a property the template omits means its
     * default, not "keep what is stored". Every setting that has a default is therefore sent with it,
     * which also resets a value an earlier template set. {@code MaxCapacity} has no default and the
     * API cannot unset it, so removing it from a template leaves the stored value.
     */
    private WorkgroupSettings settings(JsonNode props, ProvisionContext ctx) {
        List<ConfigParameter> configParameters = new ArrayList<>();
        JsonNode configNode = props != null ? ctx.engine().resolveNode(props.get("ConfigParameters")) : null;
        if (configNode != null && configNode.isString() && !configNode.stringValue(null).isBlank()) {
            configNode = parseConfigParametersAttribute(configNode.stringValue(null));
        }
        if (configNode != null && configNode.isArray()) {
            for (JsonNode entry : configNode) {
                configParameters.add(new ConfigParameter(ctx.engine().resolve(entry.path("ParameterKey")),
                        ctx.engine().resolve(entry.path("ParameterValue"))));
            }
        }
        PricePerformanceTarget target = null;
        JsonNode targetNode = props != null ? ctx.engine().resolveNode(props.get("PricePerformanceTarget")) : null;
        if (targetNode != null && targetNode.isObject()) {
            String level = ctx.engine().resolve(targetNode.path("Level"));
            target = new PricePerformanceTarget(ctx.engine().resolve(targetNode.path("Status")),
                    level == null || level.isBlank() ? null : Integer.valueOf(level.trim()));
        } else {
            target = new PricePerformanceTarget("DISABLED", null);
        }
        return new WorkgroupSettings(
                orDefault(integer(props, "BaseCapacity", ctx), RedshiftServerlessService.DEFAULT_BASE_CAPACITY),
                integer(props, "MaxCapacity", ctx),
                orDefault(bool(props, "EnhancedVpcRouting", ctx), Boolean.FALSE),
                orDefault(bool(props, "PubliclyAccessible", ctx), Boolean.FALSE),
                null,
                configParameters,
                ctx.resolveStringList(props, "SecurityGroupIds"),
                ctx.resolveStringList(props, "SubnetIds"),
                orDefault(integer(props, "Port", ctx), RedshiftServerlessService.DEFAULT_PORT),
                target,
                null,
                ctx.resolveOrDefault(props, "TrackName", RedshiftServerlessService.DEFAULT_TRACK_NAME));
    }

    private static <T> T orDefault(T value, T fallback) {
        return value != null ? value : fallback;
    }

    private static Integer integer(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return null;
        }
        return integerOf(name, value);
    }

    private static Boolean bool(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        return value == null || value.isBlank() ? null : Boolean.valueOf(value.trim());
    }

}
