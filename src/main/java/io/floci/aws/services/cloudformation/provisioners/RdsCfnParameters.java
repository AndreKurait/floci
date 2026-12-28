package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code Parameters} of a {@code DBParameterGroup} or {@code DBClusterParameterGroup}. An update resets the ones
 * the template dropped and sets the ones the group holds another value of, so a parameter set outside the stack stays.
 * What each parameter it touched held before is kept on the resource until the update settles, for a rollback.
 */
final class RdsCfnParameters {

    static final String UNDO_ATTR = "__FlociRdsParametersUndo";
    /** Upstream Floci's record of the same update, on a stack that it stored before the rollback was done. */
    static final String UPSTREAM_UNDO_ATTR = "__FlociDbParameterGroupSnapshot";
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
        return resourceType.endsWith("::DBParameterGroup") ? new Group() {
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
        JsonNode resolved = parameters == null ? null : engine.resolveNodeOmittingNoValue(parameters);
        return resolved != null && resolved.isObject() ? values(resolved) : new LinkedHashMap<>();
    }

    private static Map<String, String> values(JsonNode resolved) {
        Map<String, String> values = new LinkedHashMap<>();
        resolved.properties().forEach(entry -> {
            if (!entry.getValue().isNull()) {
                values.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
            }
        });
        return values;
    }

    /** The template's {@code Parameters}, or null when it has none; anything but a map is refused. */
    static Map<String, String> ofTemplate(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode parameters = props == null ? null : props.get("Parameters");
        JsonNode resolved = parameters == null ? null : engine.resolveNodeOmittingNoValue(parameters);
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        if (!resolved.isObject()) {
            throw new AwsException("ValidationError", "Parameters must be a map of parameter names to values", 400);
        }
        return values(resolved);
    }

    /**
     * Moves a kept group from what the previous template declared to {@code template}, null for one without
     * {@code Parameters}. As the AWS handlers do, a DB parameter group then keeps them all, and gets back a declared
     * value that was changed outside the stack with every update; a DB cluster parameter group does so only when the
     * template's parameters change, and keeps a dropped one whose value was changed outside the stack.
     */
    static void update(StackResource r, Group group, String name, String region, Map<String, String> before,
                       Map<String, String> template) {
        boolean cluster = r.getResourceType().endsWith("::DBClusterParameterGroup");
        Map<String, String> held = group.parameters();
        Map<String, String> declared = template == null ? Map.of() : template;
        Map<String, String> changed = new LinkedHashMap<>();
        List<String> dropped = new ArrayList<>();
        if (!cluster || !declared.equals(before)) {
            changed.putAll(declared);
            changed.entrySet().removeAll(held.entrySet());
            before.forEach((parameter, value) -> {
                boolean keeps = cluster ? !value.equals(held.get(parameter)) : template == null;
                if (!declared.containsKey(parameter) && !keeps) {
                    dropped.add(parameter);
                }
            });
        }
        ObjectNode undo = MAPPER.createObjectNode().put("name", name).put("region", region);
        ObjectNode restore = undo.putObject("restore");
        ObjectNode methods = undo.putObject("applyMethods");
        ArrayNode absent = undo.putArray("absent");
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
        if (!dropped.isEmpty()) {
            group.reset(dropped);
        }
        if (!changed.isEmpty()) {
            group.modify(changed, null);
        }
    }

    /** Puts back what {@link #update} changed; false when the resource's update did not keep its group. */
    static boolean rollback(RdsService rds, StackResource r) {
        JsonNode undo = CfnRollback.updateSnapshot(r, UNDO_ATTR);
        if (undo == null) {
            undo = upstreamUndo(r);
        }
        if (undo == null) {
            return false;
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
        dropUndo(r);
        return true;
    }

    static void dropUndo(StackResource r) {
        r.getAttributes().remove(UNDO_ATTR);
        r.getAttributes().remove(UPSTREAM_UNDO_ATTR);
    }

    /** {@link #UPSTREAM_UNDO_ATTR} in the form of {@link #UNDO_ATTR}, or null when the resource has none. */
    private static JsonNode upstreamUndo(StackResource r) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, UPSTREAM_UNDO_ATTR);
        if (snapshot == null) {
            return null;
        }
        Map<String, String> held = CfnRollback.snapshotTags(snapshot);
        ObjectNode undo = MAPPER.createObjectNode().put("name", r.getPhysicalId())
                .put("region", CfnRollback.snapshotText(snapshot, "region"));
        undo.set("restore", snapshot.path("tags"));
        ArrayNode absent = undo.putArray("absent");
        Ec2Tags.touchedKeys(snapshot).stream().filter(parameter -> !held.containsKey(parameter)).forEach(absent::add);
        return undo;
    }

    static Map<String, String> texts(JsonNode object) {
        Map<String, String> texts = new LinkedHashMap<>();
        object.properties().forEach(entry -> texts.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return texts;
    }
}
