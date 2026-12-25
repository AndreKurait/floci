package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** The parameters of a Query request that gives EC2 what a template gives its members. */
final class Ec2QueryForm {

    /** What a request calls each entry of a list whose own name it does not take. */
    private static final Map<String, String> ENTRIES = Map.of("BlockDeviceMappings", "BlockDeviceMapping",
            "NetworkInterfaces", "NetworkInterface", "GroupSet", "SecurityGroupId");

    private Ec2QueryForm() {
    }

    static MultivaluedMap<String, String> of(JsonNode values) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        values.properties().forEach(member -> put(request, member.getKey(), member.getValue()));
        return request;
    }

    /** Gives {@code request} the member {@code name}, a path into it, as {@code value}. */
    static void put(MultivaluedMap<String, String> request, String name, JsonNode value) {
        put(request, "", name, value);
    }

    private static void put(MultivaluedMap<String, String> request, String prefix, String name, JsonNode value) {
        if (value.isObject()) {
            value.properties().forEach(member ->
                    put(request, prefix + name + ".", member.getKey(), member.getValue()));
        } else if (value.isArray()) {
            int position = 0;
            for (JsonNode entry : value) {
                // An entry that gives nothing would leave a gap, at which EC2 stops reading.
                if (!entry.isNull() && !(entry.isContainer() && entry.isEmpty())) {
                    put(request, prefix + ENTRIES.getOrDefault(name, name) + ".", String.valueOf(++position), entry);
                }
            }
        } else if (!value.isNull()) {
            request.putSingle(prefix + name, JsonNodes.asText(value));
        }
    }

    /** Gives {@code request} the {@code tags} of a new resource of {@code resourceType} as its {@code position}th. */
    static void tag(MultivaluedMap<String, String> request, int position, String resourceType, List<Tag> tags) {
        String specification = "TagSpecification." + position;
        if (!tags.isEmpty()) {
            request.putSingle(specification + ".ResourceType", resourceType);
        }
        for (int number = 1; number <= tags.size(); number++) {
            request.putSingle(specification + ".Tag." + number + ".Key", tags.get(number - 1).getKey());
            request.putSingle(specification + ".Tag." + number + ".Value", tags.get(number - 1).getValue());
        }
    }
}
