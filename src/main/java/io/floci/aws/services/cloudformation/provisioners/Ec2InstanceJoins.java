package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.ec2.EbsKeyUser;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.SsmStateManagerService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * What a stack's {@code AWS::EC2::Instance} is joined to by requests of their own once it runs: the EBS volumes of its
 * {@code Volumes} and the SSM documents of its {@code SsmAssociations}. The stack keeps them as a JSON object with a
 * member for each of the two properties: the device by volume ID, and the parameters by document name.
 */
final class Ec2InstanceJoins {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The instance is not joined to it any more, or it is gone. */
    private static final Set<String> SEPARATE = Set.of("InvalidVolume.NotFound", "InvalidVolume.NotAttached",
            "InvalidAttachment.NotFound", "AssociationDoesNotExist");

    private final Ec2Service ec2;
    private final SsmService ssm;
    private final SsmStateManagerService stateManager;
    private final CfnResourceAccess access;

    Ec2InstanceJoins(Ec2Service ec2, SsmService ssm, SsmStateManagerService stateManager, CfnResourceAccess access) {
        this.ec2 = ec2;
        this.ssm = ssm;
        this.stateManager = stateManager;
        this.access = access;
    }

    private enum Kind {
        VOLUME("Volumes", "ec2:AttachVolume", "ec2:DetachVolume"),
        DOCUMENT("SsmAssociations", "ssm:CreateAssociation", "ssm:DeleteAssociation");

        private final String property;
        private final String joining;
        private final String separating;

        Kind(String property, String joining, String separating) {
            this.property = property;
            this.joining = joining;
            this.separating = separating;
        }
    }

    /** The request that joins the instance to the volume or document {@code name}, or that separates them. */
    record Step(Kind kind, boolean joins, String name, JsonNode with) {

        Step undone() {
            return new Step(kind, !joins, name, with);
        }

        String operation() {
            return joins ? kind.joining : kind.separating;
        }

        ObjectNode request(String instanceId) {
            ObjectNode request = MAPPER.createObjectNode().put("InstanceId", instanceId);
            request.put(kind == Kind.VOLUME ? "VolumeId" : "Name", name);
            if (joins) {
                request.set(kind == Kind.VOLUME ? "Device" : "Parameters", with);
            }
            return request;
        }
    }

    /** What the resolved values of the two properties declare. */
    static ObjectNode declared(JsonNode volumes, JsonNode associations) {
        ObjectNode declared = MAPPER.createObjectNode();
        for (JsonNode volume : entries(volumes)) {
            add(declared, Kind.VOLUME, required(volume, "VolumeId"), StringNode.valueOf(required(volume, "Device")));
        }
        for (JsonNode association : entries(associations)) {
            ObjectNode parameters = MAPPER.createObjectNode();
            for (JsonNode parameter : entries(association.path("AssociationParameters"))) {
                ArrayNode values = parameters.putArray(required(parameter, "Key"));
                entries(parameter.path("Value")).forEach(value -> values.add(JsonNodes.asText(value)));
            }
            add(declared, Kind.DOCUMENT, required(association, "DocumentName"), parameters);
        }
        return declared;
    }

    private static void add(ObjectNode declared, Kind kind, String name, JsonNode with) {
        ObjectNode joined = declared.withObject(kind.property);
        if (joined.has(name)) {
            throw new AwsException("ValidationError", "Property " + kind.property + " names " + name + " twice.", 400);
        }
        joined.set(name, with);
    }

    private static List<JsonNode> entries(JsonNode list) {
        return list == null || !list.isArray() ? List.of() : list.valueStream().toList();
    }

    private static String required(JsonNode entry, String member) {
        String value = JsonNodes.asText(entry.path(member), null);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", "Property " + member + " cannot be empty.", 400);
        }
        return value;
    }

    /** What {@link #written} gave. */
    static ObjectNode read(String joined) {
        return joined == null ? MAPPER.createObjectNode() : (ObjectNode) MAPPER.readTree(joined);
    }

    static String written(ObjectNode joined) {
        return joined.isEmpty() ? null : joined.toString();
    }

    /** {@code before} with what {@code declared} says of the properties {@code changed}, and nothing else changed. */
    static ObjectNode after(ObjectNode before, ObjectNode declared, Set<String> changed) {
        ObjectNode after = before.deepCopy();
        for (Kind kind : Kind.values()) {
            if (changed.contains(kind.property)) {
                after.remove(kind.property);
                if (declared.has(kind.property)) {
                    after.set(kind.property, declared.get(kind.property));
                }
            }
        }
        return after;
    }

    /** Separates before it joins: a volume may take the device of another one. */
    static List<Step> steps(ObjectNode from, ObjectNode to) {
        List<Step> steps = new ArrayList<>();
        addSteps(steps, false, from, to);
        addSteps(steps, true, to, from);
        return steps;
    }

    private static void addSteps(List<Step> steps, boolean joins, ObjectNode of, ObjectNode other) {
        for (Kind kind : Kind.values()) {
            of.path(kind.property).properties().stream()
                    .filter(entry -> !entry.getValue().equals(other.path(kind.property).get(entry.getKey())))
                    .forEach(entry -> steps.add(new Step(kind, joins, entry.getKey(), entry.getValue())));
        }
    }

    /**
     * Makes all of {@code steps} or none of them: when one fails, those before it are undone.
     *
     * @param undoFailed told when that fails too
     */
    void make(String region, String instanceId, List<Step> steps, Consumer<RuntimeException> undoFailed) {
        Deque<Step> undo = new ArrayDeque<>();
        try {
            for (Step step : steps) {
                if (make(region, instanceId, step)) {
                    undo.push(step.undone());
                }
            }
        } catch (RuntimeException failure) {
            for (Step step : undo) {
                try {
                    make(region, instanceId, step);
                } catch (RuntimeException undoFailure) {
                    failure.addSuppressed(undoFailure);
                    undoFailed.accept(undoFailure);
                }
            }
            throw failure;
        }
    }

    /** Returns false where there was nothing to separate. */
    private boolean make(String region, String instanceId, Step step) {
        if (step.joins()) {
            join(region, instanceId, step);
            return true;
        }
        try {
            if (step.kind() == Kind.VOLUME) {
                ec2.detachVolume(region, step.name(), instanceId, null, false);
            } else {
                stateManager.deleteAssociation(null, step.name(), instanceId, region);
            }
            return true;
        } catch (AwsException e) {
            if (SEPARATE.contains(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    private void join(String region, String instanceId, Step step) {
        if (step.kind() == Kind.VOLUME) {
            try (EbsKeyUser.Scope keys = Ec2VolumeCfnProvisioner.keyUser(access, region).enter()) {
                ec2.attachVolume(region, step.name(), instanceId, JsonNodes.asText(step.with()));
            }
            return;
        }
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        step.with().properties().forEach(entry -> parameters.put(entry.getKey(),
                entry.getValue().valueStream().map(JsonNodes::asText).toList()));
        stateManager.onAssociationCreated(ssm.createAssociation(step.name(), null, null, instanceId, null,
                parameters.isEmpty() ? null : parameters, null, region), region);
    }
}
