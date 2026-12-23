package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code Parameters} of an {@code AWS::RDS::DBParameterGroup} or {@code DBClusterParameterGroup}. An update sets
 * the ones the template changed and resets the ones it dropped, so a parameter set outside the stack stays. What each
 * parameter it touched held before is kept on the resource until the update settles, for a rollback.
 */
final class RdsCfnParameters {

    static final String UNDO_ATTR = "__FlociRdsParametersUndo";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The operations of one of the two kinds of group, on a group of one name and region. */
    interface Group {
        Map<String, String> parameters();

        Map<String, String> applyMethods();

        void modify(Map<String, String> parameters, Map<String, String> applyMethods);

        void reset(List<String> names);
    }

    private RdsCfnParameters() {
    }

    static Group group(RdsService rds, String resourceType, String name, String region) {
        return "AWS::RDS::DBParameterGroup".equals(resourceType) ? new Group() {
            @Override
            public Map<String, String> parameters() {
                return rds.getDbParameterGroup(name, region).getParameters();
            }

            @Override
            public Map<String, String> applyMethods() {
                return rds.getDbParameterGroup(name, region).getApplyMethods();
            }

            @Override
            public void modify(Map<String, String> parameters, Map<String, String> applyMethods) {
                rds.modifyDbParameterGroup(name, parameters, applyMethods, region);
            }

            @Override
            public void reset(List<String> names) {
                rds.resetDbParameterGroup(name, false, names, region);
            }
        } : new Group() {
            @Override
            public Map<String, String> parameters() {
                return rds.getDbClusterParameterGroup(name, region).getParameters();
            }

            @Override
            public Map<String, String> applyMethods() {
                return rds.getDbClusterParameterGroup(name, region).getApplyMethods();
            }

            @Override
            public void modify(Map<String, String> parameters, Map<String, String> applyMethods) {
                rds.modifyDbClusterParameterGroup(name, parameters, applyMethods, region);
            }

            @Override
            public void reset(List<String> names) {
                rds.resetDbClusterParameterGroup(name, false, names, region);
            }
        };
    }

    /** The parameters a template declares, each value as the text RDS takes. */
    static Map<String, String> declared(JsonNode parameters, CloudFormationTemplateEngine engine) {
        Map<String, String> declared = new LinkedHashMap<>();
        JsonNode resolved = parameters == null ? null : engine.resolveNodeOmittingNoValue(parameters);
        if (resolved != null && resolved.isObject()) {
            resolved.properties().forEach(entry -> {
                if (!entry.getValue().isNull()) {
                    declared.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
                }
            });
        }
        return declared;
    }

    /** Moves a kept group from what the previous template declared to what this one does. */
    static void update(StackResource r, Group group, String name, String region, Map<String, String> before,
                       Map<String, String> declared) {
        Map<String, String> changed = new LinkedHashMap<>();
        declared.forEach((parameter, value) -> {
            if (!value.equals(before.get(parameter))) {
                changed.put(parameter, value);
            }
        });
        List<String> dropped = before.keySet().stream().filter(parameter -> !declared.containsKey(parameter)).toList();
        ObjectNode undo = MAPPER.createObjectNode().put("name", name).put("region", region);
        ObjectNode restore = undo.putObject("restore");
        ObjectNode methods = undo.putObject("applyMethods");
        ArrayNode absent = undo.putArray("absent");
        Map<String, String> held = group.parameters();
        List<String> touched = new ArrayList<>(changed.keySet());
        touched.addAll(dropped);
        for (String parameter : touched) {
            if (held.containsKey(parameter)) {
                restore.put(parameter, held.get(parameter));
                methods.put(parameter, group.applyMethods().getOrDefault(parameter, "immediate"));
            } else {
                absent.add(parameter);
            }
        }
        r.getAttributes().put(UNDO_ATTR, undo.toString());
        if (!changed.isEmpty()) {
            group.modify(changed, null);
        }
        if (!dropped.isEmpty()) {
            group.reset(dropped);
        }
    }

    /** Puts back what {@link #update} changed; false when the resource's update did not keep its group. */
    static boolean rollback(RdsService rds, StackResource r) {
        String saved = r.getAttributes().get(UNDO_ATTR);
        if (saved == null) {
            return false;
        }
        JsonNode undo;
        try {
            undo = MAPPER.readTree(saved);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the saved parameters of " + r.getLogicalId(), e);
        }
        Group group = group(rds, r.getResourceType(), JsonNodes.asText(undo.path("name")),
                JsonNodes.asText(undo.path("region")));
        Map<String, String> restore = texts(undo.path("restore"));
        if (!restore.isEmpty()) {
            group.modify(restore, texts(undo.path("applyMethods")));
        }
        List<String> absent = new ArrayList<>();
        undo.path("absent").forEach(parameter -> absent.add(JsonNodes.asText(parameter)));
        if (!absent.isEmpty()) {
            group.reset(absent);
        }
        r.getAttributes().remove(UNDO_ATTR);
        return true;
    }

    private static Map<String, String> texts(JsonNode object) {
        Map<String, String> texts = new LinkedHashMap<>();
        object.properties().forEach(entry -> texts.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return texts;
    }
}
