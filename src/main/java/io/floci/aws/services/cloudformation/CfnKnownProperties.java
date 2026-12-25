package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * The properties a template gives a resource, as far as their values are known before anything is provisioned: a
 * literal or a parameter's, but not what another resource will return.
 */
public final class CfnKnownProperties {

    private final String resourceType;
    private final JsonNode properties;
    private final UnaryOperator<JsonNode> known;

    /** @param known the value of a property as the template has it, or null while that is not known */
    CfnKnownProperties(String resourceType, JsonNode properties, UnaryOperator<JsonNode> known) {
        this.resourceType = resourceType;
        this.properties = properties;
        this.known = known;
    }

    /** Whether the template gives {@code property}, known or not. */
    public boolean has(String property) {
        return properties.has(property);
    }

    /** The text the template gives {@code property}; null where it gives none, or none that is known. */
    public String text(String property) {
        if (!has(property)) {
            return null;
        }
        JsonNode value;
        try {
            value = known.apply(properties.get(property));
        } catch (AwsException unresolvable) {
            // The resource fails with this reason when it is provisioned.
            return null;
        }
        String text = value == null || !value.isValueNode() ? null : JsonNodes.asText(value, null);
        return text == null || text.isEmpty() ? null : text;
    }

    /**
     * The identifier the template gives the resource, where {@code exists} finds a resource by its values, which are
     * in the order of the type's schema. A lookup the service refuses finds none.
     */
    public Optional<String> identifying(Predicate<List<String>> exists) {
        List<String> values = new ArrayList<>();
        for (String property : CfnPrimaryIdentifiers.of(resourceType)) {
            String value = text(property);
            if (value == null) {
                return Optional.empty();
            }
            values.add(value);
        }
        return !values.isEmpty() && found(exists, values) ? Optional.of(String.join("|", values)) : Optional.empty();
    }

    private static boolean found(Predicate<List<String>> exists, List<String> values) {
        try {
            return exists.test(List.copyOf(values));
        } catch (AwsException notFound) {
            return false;
        }
    }
}
