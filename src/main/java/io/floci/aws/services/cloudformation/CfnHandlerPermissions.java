package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The IAM actions each CloudFormation resource type's schema lists for its handlers, "the AWS permissions needed to
 * invoke" one, and for its tagging. A handler calls the services behind the resource with the stack's role or the
 * caller's own credentials, and Cloud Control API's handlers do the same with a request's role.
 *
 * <p>A list holds every action the handler may call. The handler makes some of the calls only for some requests, and
 * the schema does not say which, so a caller lacking one listed action is not refused by the list alone. The actions
 * are spelled as the schema spells them, some with their service in upper case, and a few name no IAM action.
 *
 * <p>Every published resource type is here, whether Floci provisions it or not. The table is the vendored
 * {@code aws/cfn-handler-permissions.json}, generated from the published resource schemas by
 * {@code tools/aws/regen_cfn_handler_permissions.py}. A missing or malformed resource is a build defect, so loading
 * fails rather than leaving a handler without permissions.
 */
public final class CfnHandlerPermissions {

    static final String RESOURCE_NAME = "aws/cfn-handler-permissions.json";

    /** The handlers a resource type can have. */
    public enum Handler { CREATE, READ, UPDATE, DELETE, LIST }

    /**
     * The actions a resource type's tagging takes.
     *
     * @param property the JSON pointer of the property holding the tags, such as {@code /properties/Tags}, or null
     *                 when the schema names none
     */
    public record Tagging(String property, List<String> permissions) {
    }

    /** How the property that holds the tags of a resource has them. */
    enum TagForm { LIST, LAUNCH_LIST, MAP, OTHER }

    /**
     * How a resource of a type is given tags.
     *
     * @param property the JSON pointer of the property holding them, such as {@code /properties/Tags}
     * @param update   whether a resource that exists can be given other ones
     * @param system   whether CloudFormation gives it tags of its own, such as {@code aws:cloudformation:stack-name}
     */
    record Tags(String property, TagForm form, boolean update, boolean system) {
    }

    private record ResourceType(Map<Handler, List<String>> handlers, Tagging tagging, Tags tags) {
    }

    private static final class Holder {
        static final Map<String, ResourceType> TYPES = VendoredResources.read(RESOURCE_NAME,
                "CloudFormation handler permissions", CfnHandlerPermissions::vendored);
    }

    private CfnHandlerPermissions() {
    }

    /** Whether AWS publishes a schema of {@code resourceType}. */
    public static boolean isPublished(String resourceType) {
        return Holder.TYPES.containsKey(resourceType);
    }

    /**
     * The actions the schema of {@code resourceType} lists for {@code handler}, or empty when the type has no such
     * handler or no published schema.
     */
    public static Optional<List<String>> of(String resourceType, Handler handler) {
        return Optional.ofNullable(Holder.TYPES.get(resourceType)).map(type -> type.handlers().get(handler));
    }

    /** What the schema of {@code resourceType} says its tagging takes, or empty when it lists no permissions for it. */
    public static Optional<Tagging> tagging(String resourceType) {
        return Optional.ofNullable(Holder.TYPES.get(resourceType)).map(ResourceType::tagging);
    }

    /** How a resource of {@code resourceType} is given tags, or empty when its schema names no property for them. */
    static Optional<Tags> tags(String resourceType) {
        return Optional.ofNullable(Holder.TYPES.get(resourceType)).map(ResourceType::tags);
    }

    static Map<String, ResourceType> vendored(InputStream in) {
        JsonNode types = JacksonConfig.jsonMapper().readTree(in).path("types");
        if (!types.isObject() || types.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " has no resource types");
        }
        Map<String, ResourceType> found = new HashMap<>();
        for (Map.Entry<String, JsonNode> type : types.properties()) {
            JsonNode declared = type.getValue().path("handlers");
            if (!declared.isObject()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + type.getKey()
                        + " handlers that are no object");
            }
            Map<Handler, List<String>> handlers = new EnumMap<>(Handler.class);
            for (Map.Entry<String, JsonNode> handler : declared.properties()) {
                handlers.put(handler(type.getKey(), handler.getKey()), actions(type.getKey(), handler.getValue()));
            }
            JsonNode tagging = type.getValue().path("tagging");
            found.put(type.getKey(), new ResourceType(handlers, tagging.isMissingNode() ? null
                    : new Tagging(tagProperty(type.getKey(), tagging.path("property")),
                            actions(type.getKey(), tagging.path("permissions"))),
                    tags(type.getKey(), type.getValue().path("tags"))));
        }
        return Map.copyOf(found);
    }

    private static Handler handler(String resourceType, String name) {
        for (Handler handler : Handler.values()) {
            if (handler.name().toLowerCase(Locale.ROOT).equals(name)) {
                return handler;
            }
        }
        throw new IllegalStateException(RESOURCE_NAME + " gives " + resourceType + " the unknown handler " + name);
    }

    private static Tags tags(String resourceType, JsonNode declared) {
        if (declared.isMissingNode()) {
            return null;
        }
        String form = JsonNodes.asText(declared.path("form"), "");
        String property = tagProperty(resourceType, declared.path("property"));
        for (TagForm known : TagForm.values()) {
            if (property != null && known.name().toLowerCase(Locale.ROOT).replace('_', '-').equals(form)) {
                return new Tags(property, known, !declared.has("update"), !declared.has("system"));
            }
        }
        throw new IllegalStateException(RESOURCE_NAME + " gives " + resourceType + " tags without a property or a known"
                + " form: " + declared);
    }

    private static String tagProperty(String resourceType, JsonNode property) {
        if (property.isMissingNode()) {
            return null;
        }
        if (!property.isString()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + resourceType + " a tag property that is no text");
        }
        return property.stringValue();
    }

    private static List<String> actions(String resourceType, JsonNode listed) {
        if (!listed.isArray()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + resourceType + " permissions that are no list");
        }
        List<String> actions = new ArrayList<>();
        for (JsonNode action : listed) {
            if (!action.isString()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + resourceType
                        + " a permission that is no text");
            }
            actions.add(action.stringValue());
        }
        return List.copyOf(actions);
    }
}
