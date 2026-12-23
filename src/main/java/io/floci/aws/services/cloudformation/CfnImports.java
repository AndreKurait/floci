package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which exports a deployed template imports. CloudFormation refuses to change or remove an export
 * while a stack imports it, so each stack keeps the names it imports as of its last committed
 * operation, and the check reads them instead of resolving every stack's template again.
 *
 * <p>The names are read from the template, not from the lookups an operation happened to make: an
 * update provisions only the resources it changes, but a resource it leaves alone still imports what
 * it imported. The walk takes what the deployment keeps: a resource or output whose {@code Condition}
 * is false, and the branch an {@code Fn::If} does not choose, import nothing. The name is resolved as
 * the deployment resolves it, so a parameter, a mapping or {@code Fn::Sub} in it is read; one that
 * cannot be resolved here names nothing, as the lookup that needs it fails the operation first.
 */
final class CfnImports {

    private static final Logger LOG = Logger.getLogger(CfnImports.class);

    private CfnImports() {
    }

    /**
     * The export names {@code template}'s Resources and Outputs import, sorted. {@code engine} resolves a
     * name over the deployment's parameters and mappings; {@code conditions} are the deployment's.
     */
    static Set<String> importedNames(JsonNode template, CloudFormationTemplateEngine engine,
                                     Map<String, Boolean> conditions) {
        Set<String> names = new TreeSet<>();
        for (String section : new String[] {"Resources", "Outputs"}) {
            for (Map.Entry<String, JsonNode> entry : template.path(section).properties()) {
                String condition = JsonNodes.asText(entry.getValue().path("Condition"), null);
                if (condition == null || conditions.getOrDefault(condition, false)) {
                    collect(entry.getValue(), engine, conditions, names);
                }
            }
        }
        return names;
    }

    private static void collect(JsonNode node, CloudFormationTemplateEngine engine,
                                Map<String, Boolean> conditions, Set<String> names) {
        if (node.isObject()) {
            if (node.has("Fn::ImportValue")) {
                addName(node.get("Fn::ImportValue"), engine, names);
                return;
            }
            JsonNode choice = node.get("Fn::If");
            if (choice != null && choice.isArray() && choice.size() >= 3) {
                String condition = JsonNodes.asText(choice.get(0));
                collect(choice.get(conditions.getOrDefault(condition, false) ? 1 : 2), engine, conditions, names);
                return;
            }
        }
        for (JsonNode child : node) {
            collect(child, engine, conditions, names);
        }
    }

    private static void addName(JsonNode name, CloudFormationTemplateEngine engine, Set<String> names) {
        try {
            String resolved = engine.resolveWithoutDynamicReferences(name);
            if (!resolved.isEmpty()) {
                names.add(resolved);
            }
        } catch (AwsException e) {
            LOG.debugv("An Fn::ImportValue name could not be resolved while listing imports: {0}", e.getMessage());
        }
    }
}
