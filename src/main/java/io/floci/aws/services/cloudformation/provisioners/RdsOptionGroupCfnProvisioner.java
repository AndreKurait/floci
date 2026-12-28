package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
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
public class RdsOptionGroupCfnProvisioner extends RdsCfnLifecycle implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::RDS::OptionGroup";
    private static final int NAME_MAX_LENGTH = 255;

    private final RdsService rds;

    @Inject
    public RdsOptionGroupCfnProvisioner(RdsService rds) {
        this.rds = rds;
    }

    @Override
    RdsService rds() {
        return rds;
    }

    @Override
    String type() {
        return TYPE;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String engineName = required(ctx, props, "EngineName");
        String majorEngineVersion = required(ctx, props, "MajorEngineVersion");
        String description = required(ctx, props, "OptionGroupDescription");
        List<OptionGroupOption> options = options(props, ctx.engine());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean stub = isStub(r, ctx);
        NamedChange change = ctx.changes(TYPE, props, ctx.resolveOptional(props, "OptionGroupName"),
                r.getLogicalId(), NAME_MAX_LENGTH, true, name -> name.toLowerCase(Locale.ROOT), stub);
        if (ctx.isUpdate() && !change.replaces()) {
            update(r, ctx, change.name(), options, tags);
        } else {
            create(r, ctx, stub, () -> createGroup(r, ctx, change.name(), engineName, majorEngineVersion, description,
                    options, tags));
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private void createGroup(StackResource r, ProvisionContext ctx, String name, String engineName,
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

    private void update(StackResource r, ProvisionContext ctx, String name, List<OptionGroupOption> options,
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

        updateInPlace(r, ctx, name, group.getOptionGroupArn(), new HashMap<>(group.getTags()), tags,
                () -> {
                    if (!include.isEmpty() || !remove.isEmpty()) {
                        rds.modifyOptionGroup(name, include, remove, ctx.region());
                    }
                });
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        snapshot.set("options", MAPPER.valueToTree(rds.getOptionGroup(name, region).getOptions()));
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        List<OptionGroupOption> options = new ArrayList<>();
        snapshot.path("options").forEach(option -> options.add(MAPPER.convertValue(option, OptionGroupOption.class)));
        return rds.replaceOptionGroupOptions(name, options, region).getOptionGroupArn();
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
            JsonNode declaredSettings = configuration.path("OptionSettings");
            // Only a list's settings are read for the roles they name, so none may be given in another form.
            if (!declaredSettings.isArray() && !declaredSettings.isMissingNode() && !declaredSettings.isNull()) {
                throw CfnPropertyTypes.modelValidation(
                        "#/OptionConfigurations/" + options.size() + "/OptionSettings: expected type: JSONArray)");
            }
            Map<String, String> settings = new LinkedHashMap<>();
            declaredSettings.forEach(setting -> {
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
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("option group", physicalId, () -> rds.deleteOptionGroup(physicalId, region),
                "OptionGroupNotFoundFault");
    }
}
