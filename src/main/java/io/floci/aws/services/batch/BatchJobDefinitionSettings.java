package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Request validation for the job definition members that RegisterJobDefinition takes besides
 * {@code containerProperties} and {@code nodeProperties}: the ECS and EKS shapes, the consumable
 * resources, the scheduling priority and tag propagation. The two shapes are kept as the nested
 * structure the request carried, since only the members named here decide whether it is accepted.
 */
final class BatchJobDefinitionSettings {
    private static final int MAX_SCHEDULING_PRIORITY = 9999;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> OBJECT_MAP = new TypeReference<>() {
    };

    private BatchJobDefinitionSettings() {
    }

    /**
     * A request with the {@code privileged} of each of its containers as the boolean it names, read as IAM reads
     * {@code batch:Privileged} and {@code batch:EKSPrivileged} from it. A value that names none is refused, so none
     * that IAM read nothing from makes a container privileged.
     */
    static JsonNode withPrivilegedRead(JsonNode request) {
        JsonNode read = request.deepCopy();
        readPrivileged(read.path("containerProperties"));
        readPrivilegedOfEach(read);
        for (JsonNode range : read.path("nodeProperties").path("nodeRangeProperties")) {
            readPrivileged(range.path("container"));
            readPrivilegedOfEach(range);
        }
        return read;
    }

    /** The containers of the tasks and the pod that {@code holder}, a request or one of its node ranges, has. */
    private static void readPrivilegedOfEach(JsonNode holder) {
        for (JsonNode task : holder.path("ecsProperties").path("taskProperties")) {
            task.path("containers").forEach(BatchJobDefinitionSettings::readPrivileged);
        }
        JsonNode pod = holder.path("eksProperties").path("podProperties");
        for (String containers : List.of("containers", "initContainers")) {
            pod.path(containers).forEach(container -> readPrivileged(container.path("securityContext")));
        }
    }

    private static void readPrivileged(JsonNode holder) {
        if (holder instanceof ObjectNode settings && settings.hasNonNull("privileged")) {
            settings.put("privileged", JsonBooleanCoercion.fromJson(settings.get("privileged"),
                    "DECIMAL_VALUE can not be converted to a Boolean"));
        }
    }

    /** The {@code ecsProperties} of a request: at least one task, each container naming an image. */
    static Map<String, Object> ecsProperties(JsonNode node) {
        requireObject(node, "ecsProperties");
        JsonNode tasks = node.path("taskProperties");
        if (!tasks.isArray() || tasks.isEmpty()) {
            throw client("ecsProperties.taskProperties must list at least one task.");
        }
        for (JsonNode task : tasks) {
            requireObject(task, "ecsProperties.taskProperties entry");
            requireImages(task.path("containers"), "ecsProperties.taskProperties containers");
        }
        return MAPPER.convertValue(node, OBJECT_MAP);
    }

    /** The {@code eksProperties} of a request: pod containers, when given, each naming an image. */
    static Map<String, Object> eksProperties(JsonNode node) {
        requireObject(node, "eksProperties");
        JsonNode pod = node.path("podProperties");
        if (!pod.isMissingNode() && !pod.isNull()) {
            requireObject(pod, "eksProperties.podProperties");
            requireImages(pod.path("containers"), "eksProperties.podProperties containers");
            requireImages(pod.path("initContainers"), "eksProperties.podProperties initContainers");
        }
        return MAPPER.convertValue(node, OBJECT_MAP);
    }

    /** The {@code consumableResourceProperties} of a request, as a list of resource and quantity pairs. */
    static Map<String, Object> consumableResourceProperties(JsonNode node) {
        requireObject(node, "consumableResourceProperties");
        JsonNode list = node.path("consumableResourceList");
        if (!list.isArray() || list.isEmpty()) {
            throw client("consumableResourceProperties.consumableResourceList must list at least one resource.");
        }
        List<Map<String, Object>> resources = new ArrayList<>();
        for (JsonNode item : list) {
            String resource = item.hasNonNull("consumableResource")
                    ? JsonNodes.asText(item.path("consumableResource")) : null;
            if (resource == null || resource.isBlank()) {
                throw client("consumableResourceList consumableResource is required.");
            }
            JsonNode amount = item.path("quantity");
            long quantity = amount.isNumber() || amount.isString()
                    ? JsonNodes.asLong(amount, Long.MIN_VALUE) : Long.MIN_VALUE;
            if (quantity == Long.MIN_VALUE) {
                throw client("consumableResourceList quantity is required.");
            }
            if (quantity < 0) {
                throw client("consumableResourceList quantity must not be negative.");
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("consumableResource", resource);
            entry.put("quantity", quantity);
            resources.add(entry);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("consumableResourceList", resources);
        return out;
    }

    /** The resources that {@link #consumableResourceProperties} read, none of null. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> consumableResources(Map<String, Object> properties) {
        return properties == null ? List.of() : (List<Map<String, Object>>) properties.get("consumableResourceList");
    }

    /** The {@code schedulingPriority} of a request, or null when it has none. */
    static Integer schedulingPriority(JsonNode node) {
        return schedulingPriority(node, "schedulingPriority");
    }

    static Integer schedulingPriority(JsonNode node, String member) {
        if (absent(node)) {
            return null;
        }
        int priority = node.isNumber() || node.isString() ? JsonNodes.asInt(node, -1) : -1;
        if (priority < 0 || priority > MAX_SCHEDULING_PRIORITY) {
            throw client(member + " must be an integer between 0 and " + MAX_SCHEDULING_PRIORITY + ".");
        }
        return priority;
    }

    /** The {@code propagateTags} of a request, or null when it has none. */
    static Boolean propagateTags(JsonNode node) {
        if (absent(node)) {
            return null;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        String text = node.isString() ? node.stringValue().trim() : "";
        if ("true".equals(text) || "false".equals(text)) {
            return Boolean.valueOf(text);
        }
        throw client("propagateTags must be a boolean.");
    }

    private static void requireImages(JsonNode containers, String member) {
        if (absent(containers)) {
            return;
        }
        if (!containers.isArray()) {
            throw client(member + " must be a list.");
        }
        for (JsonNode container : containers) {
            requireObject(container, member + " entry");
            String image = container.hasNonNull("image") ? JsonNodes.asText(container.path("image")) : null;
            if (image == null || image.isBlank()) {
                throw client(member + " must each specify an image.");
            }
        }
    }

    private static void requireObject(JsonNode node, String member) {
        if (node == null || !node.isObject()) {
            throw client(member + " must be an object.");
        }
    }

    private static boolean absent(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode();
    }

    private static AwsException client(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
