package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code BlockDeviceMappings} of an {@code AWS::EC2::Instance} as an update compares them: "you can modify only the
 * DeleteOnTermination parameter for the attached volumes without interrupting the instance. Modifying any other
 * parameter results in instance replacement."
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-instance.html">AWS::EC2::Instance</a>
 */
public final class Ec2InstanceBlockDevices {

    public static final String PROPERTY = "BlockDeviceMappings";
    static final String INSTANCE = "AWS::EC2::Instance";

    private static final String DEVICE_NAME = "DeviceName";
    private static final String EBS = "Ebs";
    private static final String DELETE_ON_TERMINATION = "DeleteOnTermination";

    private Ec2InstanceBlockDevices() {
    }

    /**
     * What of {@code mappings} replaces the instance when it differs: each device's settings but its
     * {@code DeleteOnTermination}, by device, since the schema gives the list no order. A device that
     * names nothing else is left out. Scalars are text, so {@code 16} is {@code "16"}. Anything but a
     * list, an intrinsic function that gives one, stays as it is.
     */
    public static JsonNode replacing(JsonNode mappings) {
        ObjectNode byDevice = JsonNodeFactory.instance.objectNode();
        if (mappings == null || mappings.isNull() || mappings.isMissingNode()) {
            return byDevice;
        }
        if (!mappings.isArray()) {
            return mappings;
        }
        for (JsonNode mapping : mappings) {
            if (!(asText(mapping) instanceof ObjectNode settings) || !settings.has(DEVICE_NAME)) {
                byDevice.set(mapping.toString(), mapping);
                continue;
            }
            if (settings.get(EBS) instanceof ObjectNode ebs) {
                ebs.remove(DELETE_ON_TERMINATION);
                if (ebs.isEmpty()) {
                    settings.remove(EBS);
                }
            }
            JsonNode name = settings.remove(DEVICE_NAME);
            if (settings.isEmpty()) {
                continue;
            }
            if (name.isObject()) {
                // A device name no engine has resolved yet, kept where a search for its references finds it.
                settings.set(DEVICE_NAME, name);
            }
            byDevice.set(device(name), settings);
        }
        return byDevice;
    }

    /** The {@code DeleteOnTermination} that {@code mappings} set, as text, by device; one without it is not there. */
    public static Map<String, String> terminationFlags(JsonNode mappings) {
        Map<String, String> flags = new LinkedHashMap<>();
        if (mappings != null && mappings.isArray()) {
            for (JsonNode mapping : mappings) {
                JsonNode flag = mapping.path(EBS).path(DELETE_ON_TERMINATION);
                if (!flag.isMissingNode() && !flag.isNull()) {
                    flags.put(device(mapping.path(DEVICE_NAME)), JsonNodes.asText(flag));
                }
            }
        }
        return flags;
    }

    /** The device as EC2 compares names: a bare {@code xvdf} is {@code /dev/xvdf}. */
    public static String device(JsonNode name) {
        return name.isValueNode() ? device(JsonNodes.asText(name)) : name.toString();
    }

    public static String device(String name) {
        return name.startsWith("/") ? name : "/dev/" + name;
    }

    /** A copy of the node with every scalar as text and without its null members. */
    private static JsonNode asText(JsonNode node) {
        if (!node.isObject()) {
            return node.isValueNode() ? StringNode.valueOf(JsonNodes.asText(node)) : node;
        }
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        node.properties().iterator().forEachRemaining(member -> {
            if (!member.getValue().isNull()) {
                copy.set(member.getKey(), asText(member.getValue()));
            }
        });
        return copy;
    }
}
