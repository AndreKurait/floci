package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.OptionGroupOption;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Provisions {@code AWS::RDS::OptionGroup} through the RDS service. {@code Ref} is the group's name, which RDS stores
 * in lower case. Only {@code OptionConfigurations} and {@code Tags} update in place, and a change to anything else
 * makes a new group. An update sends the options the template gained or changed and removes the ones it dropped, so
 * an option or a tag added outside the stack stays.
 */
@ApplicationScoped
public class RdsOptionGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::RDS::OptionGroup";
    private static final int NAME_MAX_LENGTH = 255;
    static final String SNAPSHOT_ATTR = "__FlociRdsOptionGroupUpdateSnapshot";
    static final String TAG_KEYS_ATTR = "__FlociRdsOptionGroupTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RdsService rds;

    @Inject
    public RdsOptionGroupCfnProvisioner(RdsService rds) {
        this.rds = rds;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String engineName = required(ctx, props, "EngineName");
        String majorEngineVersion = required(ctx, props, "MajorEngineVersion");
        String description = required(ctx, props, "OptionGroupDescription");
        List<OptionGroupOption> options = options(props, ctx.engine());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no group.
        boolean stub = ctx.isUpdate()
                && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "OptionGroupName"),
                r.getLogicalId(), NAME_MAX_LENGTH, true, name -> name.toLowerCase(Locale.ROOT), stub);
        if (ctx.isUpdate() && !change.replaces()) {
            updateInPlace(r, ctx, change.name(), options, tags);
        } else {
            try {
                create(r, ctx, change.name(), engineName, majorEngineVersion, description, options, tags);
            } catch (RuntimeException failure) {
                if (ctx.isUpdate() && !stub) {
                    // The replacement is not there, so the group the update started from is untouched.
                    r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
                }
                throw failure;
            }
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private void create(StackResource r, ProvisionContext ctx, String name, String engineName,
                        String majorEngineVersion, String description, List<OptionGroupOption> options,
                        Map<String, String> tags) {
        rds.createOptionGroup(name, engineName, majorEngineVersion, description, tags, ctx.region());
        r.setPhysicalId(name);
        CfnRollback.guarded(r, ctx, true, () -> delete(TYPE, name, ctx.region()), () -> { }, () -> {
            if (!options.isEmpty()) {
                rds.modifyOptionGroup(name, options, List.of(), ctx.region());
            }
        });
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, String name, List<OptionGroupOption> options,
                               Map<String, String> tags) {
        OptionGroup group = rds.getOptionGroup(name, ctx.region());
        List<OptionGroupOption> before = options(ctx.priorProperties(), ctx.priorEngine());
        Set<JsonNode> unchanged = before.stream().map(option -> (JsonNode) MAPPER.valueToTree(option))
                .collect(Collectors.toSet());
        List<OptionGroupOption> include = options.stream()
                .filter(option -> !unchanged.contains((JsonNode) MAPPER.valueToTree(option))).toList();
        Set<String> declared = options.stream().map(OptionGroupOption::getOptionName).collect(Collectors.toSet());
        List<String> remove = before.stream().map(OptionGroupOption::getOptionName)
                .filter(option -> !declared.contains(option)).distinct().toList();

        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", ctx.region());
        snapshot.put("name", name);
        snapshot.set("options", MAPPER.valueToTree(group.getOptions()));
        Ec2Tags.snapshotOwned(snapshot, owned, tags, new HashMap<>(group.getTags()),
                r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(snapshot), () -> {
            if (!include.isEmpty() || !remove.isEmpty()) {
                rds.modifyOptionGroup(name, include, remove, ctx.region());
            }
            retag(group.getOptionGroupArn(), owned, tags);
        });
    }

    /** Puts the options and the tags the stack owns back as they were when the update began. */
    private void restore(JsonNode snapshot) {
        String name = JsonNodes.asText(snapshot.path("name"));
        String region = JsonNodes.asText(snapshot.path("region"));
        List<OptionGroupOption> options = new ArrayList<>();
        snapshot.path("options").forEach(option -> options.add(MAPPER.convertValue(option, OptionGroupOption.class)));
        OptionGroup group = rds.replaceOptionGroupOptions(name, options, region);
        List<String> touched = new ArrayList<>();
        snapshot.path("touched").forEach(key -> touched.add(JsonNodes.asText(key)));
        retag(group.getOptionGroupArn(), touched, CfnRollback.snapshotTags(snapshot));
    }

    private void retag(String arn, Iterable<String> managed, Map<String, String> desired) {
        List<String> dropped = new ArrayList<>();
        managed.forEach(key -> {
            if (!desired.containsKey(key)) {
                dropped.add(key);
            }
        });
        if (!dropped.isEmpty() || !desired.isEmpty()) {
            rds.replaceTags(arn, desired, dropped);
        }
    }

    private static String required(ProvisionContext ctx, JsonNode props, String name) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw CfnPropertyTypes.modelValidation("#: required key [" + name + "] not found)");
        }
        return value;
    }

    /** The template's options, each with its security groups in one order, so that a reordered list is no change. */
    private static List<OptionGroupOption> options(JsonNode props, CloudFormationTemplateEngine engine) {
        List<OptionGroupOption> options = new ArrayList<>();
        JsonNode configurations = props == null || !props.hasNonNull("OptionConfigurations") ? null
                : engine.resolveNode(props.get("OptionConfigurations"));
        if (configurations == null || configurations.isNull()) {
            return options;
        }
        if (!configurations.isArray()) {
            throw CfnPropertyTypes.modelValidation("#/OptionConfigurations: expected type: JSONArray)");
        }
        for (JsonNode configuration : configurations) {
            String optionName = text(configuration, "OptionName");
            if (optionName == null) {
                throw CfnPropertyTypes.modelValidation(
                        "#/OptionConfigurations/" + options.size() + ": required key [OptionName] not found)");
            }
            OptionGroupOption option = new OptionGroupOption(optionName);
            option.setOptionVersion(text(configuration, "OptionVersion"));
            option.setPort(port(configuration, optionName));
            Map<String, String> settings = new LinkedHashMap<>();
            configuration.path("OptionSettings").forEach(setting -> {
                String settingName = text(setting, "Name");
                if (settingName != null) {
                    settings.put(settingName, text(setting, "Value"));
                }
            });
            option.setOptionSettings(settings);
            option.setVpcSecurityGroupMemberships(sorted(configuration.path("VpcSecurityGroupMemberships")));
            option.setDbSecurityGroupMemberships(sorted(configuration.path("DBSecurityGroupMemberships")));
            options.add(option);
        }
        return options;
    }

    private static Integer port(JsonNode configuration, String optionName) {
        String port = text(configuration, "Port");
        try {
            return port == null ? null : Integer.valueOf(port.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "Port must be an integer for option " + optionName + ".", 400);
        }
    }

    private static String text(JsonNode node, String name) {
        String value = JsonNodes.asText(node.path(name), null);
        return value == null || value.isBlank() ? null : value;
    }

    private static List<String> sorted(JsonNode values) {
        List<String> sorted = new ArrayList<>();
        values.forEach(value -> sorted.add(JsonNodes.asText(value)));
        sorted.sort(null);
        return sorted;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("option group", physicalId, () -> rds.deleteOptionGroup(physicalId, region),
                "OptionGroupNotFoundFault");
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
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /** Keeps the snapshot of an in-place undo that failed, for ContinueUpdateRollback to retry. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, an in-place update from the snapshot taken before it, which
     * survives a failed restore for ContinueUpdateRollback to retry.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        restore(snapshot);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
