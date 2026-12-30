package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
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
import java.util.stream.StreamSupport;

/**
 * Provisions {@code AWS::RDS::OptionGroup} through the RDS service. {@code Ref} is the group's name, which RDS stores
 * in lower case. Only {@code OptionConfigurations} and {@code Tags} update in place, and a change to anything else
 * makes a new group. An update sends the options the template gained or changed and removes the ones it dropped, so
 * an option or a tag added outside the stack stays.
 */
@ApplicationScoped
public class RdsOptionGroupCfnProvisioner extends RdsCfnLifecycle {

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
        begin(r);
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        List<OptionGroupOption> options = options(given);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        NamedChange change = ctx.changes(TYPE, props, text(given, "OptionGroupName"), r.getLogicalId(),
                NAME_MAX_LENGTH, true, name -> name.toLowerCase(Locale.ROOT), isStub(r, ctx));
        if (ctx.isUpdate() && !change.replaces()) {
            update(r, ctx, change.name(), options, tags);
        } else {
            create(r, ctx, change.name(), given, options, tags);
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private void create(StackResource r, ProvisionContext ctx, String name, JsonNode given,
                        List<OptionGroupOption> options, Map<String, String> tags) {
        String region = ctx.region();
        create(name, "OptionGroupAlreadyExistsFault", () -> rds.createOptionGroup(name, text(given, "EngineName"),
                text(given, "MajorEngineVersion"), text(given, "OptionGroupDescription"), tags, region));
        r.setPhysicalId(name);
        CfnRollback.guarded(r, ctx, true, () -> delete(TYPE, name, region), () -> { }, () -> {
            if (!options.isEmpty()) {
                rds.modifyOptionGroup(name, options, List.of(), region);
            }
        });
    }

    private void update(StackResource r, ProvisionContext ctx, String name, List<OptionGroupOption> options,
                        Map<String, String> tags) {
        String region = ctx.region();
        OptionGroup group = rds.getOptionGroup(name, region);
        List<OptionGroupOption> before = ctx.priorProperties() == null ? List.of()
                : options(CfnPropertyTypes.readValidated(TYPE, ctx.priorProperties(), ctx.priorEngine()));
        Set<JsonNode> unchanged = before.stream().map(option -> (JsonNode) MAPPER.valueToTree(option))
                .collect(Collectors.toSet());
        List<OptionGroupOption> include = options.stream()
                .filter(option -> !unchanged.contains((JsonNode) MAPPER.valueToTree(option))).toList();
        Set<String> declared = options.stream().map(OptionGroupOption::getOptionName).collect(Collectors.toSet());
        List<String> remove = before.stream().map(OptionGroupOption::getOptionName)
                .filter(option -> !declared.contains(option)).distinct().toList();

        updateInPlace(r, ctx, name, group.getOptionGroupArn(), new HashMap<>(group.getTags()), tags, () -> {
            if (!include.isEmpty() || !remove.isEmpty()) {
                rds.modifyOptionGroup(name, include, remove, region);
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
    private static List<OptionGroupOption> options(JsonNode given) {
        List<OptionGroupOption> options = new ArrayList<>();
        for (JsonNode configuration : given.path("OptionConfigurations")) {
            OptionGroupOption option = new OptionGroupOption(text(configuration, "OptionName"));
            option.setOptionVersion(text(configuration, "OptionVersion"));
            option.setPort(configuration.hasNonNull("Port") ? configuration.get("Port").intValue() : null);
            Map<String, String> settings = new LinkedHashMap<>();
            for (JsonNode setting : configuration.path("OptionSettings")) {
                if (setting.hasNonNull("Name")) {
                    settings.put(text(setting, "Name"), text(setting, "Value"));
                }
            }
            option.setOptionSettings(settings);
            option.setVpcSecurityGroupMemberships(sorted(configuration.path("VpcSecurityGroupMemberships")));
            option.setDbSecurityGroupMemberships(sorted(configuration.path("DBSecurityGroupMemberships")));
            options.add(option);
        }
        return options;
    }

    private static String text(JsonNode node, String name) {
        return JsonNodes.asText(node.path(name), null);
    }

    private static List<String> sorted(JsonNode values) {
        return StreamSupport.stream(values.spliterator(), false).map(JsonNodes::asText).sorted().toList();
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
