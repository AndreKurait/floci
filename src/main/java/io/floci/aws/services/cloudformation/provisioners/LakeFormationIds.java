package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * The names CloudFormation gives what a stack makes in Lake Formation. A grant and an LF-Tag association are named by
 * their JSON, in which an absent member is null. The physical ID a stack keeps is a JSON array of what a delete needs,
 * {@link #shown} is what CloudFormation shows for it.
 */
final class LakeFormationIds {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SEPARATOR = "|";

    private LakeFormationIds() {
    }

    /** The name of an LF-Tag of {@code catalog}, null for the account's own. */
    static String tag(String key, String catalog) {
        return catalog == null ? key : MAPPER.createArrayNode().add(key).add(catalog).toString();
    }

    /** The name of the LF-Tags {@code keys} on {@code resource}; their values are not part of it. */
    static String association(ObjectNode resource, List<String> keys) {
        ArrayNode id = MAPPER.createArrayNode().add(resource);
        ArrayNode tags = id.addArray();
        keys.forEach(tags::add);
        return id.toString();
    }

    /** The name of what {@code principal} may do with {@code resource}; {@code entry} is a batch entry's own ID. */
    static String grant(String principal, ObjectNode resource, String catalog, String entry) {
        return MAPPER.createArrayNode().add(principal).add(resource).add(catalog).add(entry).toString();
    }

    /** The parts of an ID that one of the methods above gave; the only one of a name that is not an array. */
    static JsonNode parts(String physicalId) {
        return physicalId.startsWith("[") ? MAPPER.readTree(physicalId) : MAPPER.createArrayNode().add(physicalId);
    }

    static String shown(String physicalId) {
        if (physicalId == null || !physicalId.startsWith("[")) {
            return physicalId;
        }
        JsonNode parts = parts(physicalId);
        if (parts.path(0).isObject()) {
            return parts.path(0) + SEPARATOR + tags(parts);
        }
        String entry = JsonNodes.asText(parts.path(3), null);
        if (parts.size() == 2 || entry != null) {
            return entry == null ? JsonNodes.asText(parts.path(0)) : entry;
        }
        return principal(parts) + SEPARATOR + parts.path(1);
    }

    /** The {@code PrincipalIdentifier} of a grant. */
    static JsonNode principal(JsonNode parts) {
        return MAPPER.createObjectNode().set("DataLakePrincipalIdentifier", parts.path(0));
    }

    /** The {@code TagsIdentifier} of an association. */
    static JsonNode tags(JsonNode parts) {
        ArrayNode tags = MAPPER.createArrayNode();
        parts.path(1).forEach(key -> tags.addObject().putNull("CatalogId").<ObjectNode>set("TagKey", key)
                .putNull("TagValues"));
        return tags;
    }

    /** The {@code given} resource with every member that a resource of a grant can have. */
    static ObjectNode grantResource(JsonNode given) {
        ObjectNode resource = associationResource(given);
        put(resource, given, "DataLocation", "CatalogId", "ResourceArn");
        put(resource, given, "DataCellsFilter", "TableCatalogId", "DatabaseName", "TableName", "Name");
        put(resource, given, "LFTag", "CatalogId", "TagKey", "TagValues");
        put(resource, given, "LFTagPolicy", "CatalogId", "ResourceType", "Expression");
        return resource;
    }

    /** The {@code given} resource with every member that one with LF-Tags can have. */
    static ObjectNode associationResource(JsonNode given) {
        ObjectNode resource = MAPPER.createObjectNode();
        put(resource, given, "Catalog");
        put(resource, given, "Database", "CatalogId", "Name");
        put(resource, given, "Table", "CatalogId", "DatabaseName", "Name", "TableWildcard");
        put(resource, given, "TableWithColumns", "CatalogId", "DatabaseName", "Name", "ColumnNames", "ColumnWildcard");
        return resource;
    }

    private static void put(ObjectNode resource, JsonNode given, String kind, String... members) {
        if (!given.hasNonNull(kind)) {
            resource.putNull(kind);
            return;
        }
        ObjectNode named = resource.putObject(kind);
        for (String member : members) {
            named.set(member, given.get(kind).hasNonNull(member) ? given.get(kind).get(member)
                    : MAPPER.nullNode());
        }
        given.get(kind).properties().forEach(member -> named.putIfAbsent(member.getKey(), member.getValue()));
    }
}
