package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The {@code ParameterOverrides} of a request for stack instances. "To set an overridden parameter back to the value
 * specified in the StackSet, specify a parameter list but don't include the parameter in the list. To leave all
 * parameters set to their present values, don't specify this property at all."
 *
 * @param given  whether the request has the list, which can be an empty one
 * @param values the values it sets
 * @param kept   the parameters it leaves at their present value, with {@code UsePreviousValue}
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_UpdateStackInstances.html">
 *      UpdateStackInstances</a>
 */
public record ParameterOverrides(boolean given, Map<String, String> values, Set<String> kept) {

    static final ParameterOverrides UNCHANGED = new ParameterOverrides(false, Map.of(), Set.of());

    private static final Logger LOG = Logger.getLogger(ParameterOverrides.class);
    private static final String LIST = "ParameterOverrides";

    static ParameterOverrides of(MultivaluedMap<String, String> params) {
        Map<String, String> values = new LinkedHashMap<>();
        Set<String> kept = new LinkedHashSet<>();
        boolean given = params.containsKey(LIST);
        for (AwsQueryLists.IndexedMember parameter : AwsQueryLists.members(params, LIST, null)) {
            given = true;
            String key = params.getFirst(parameter.prefix() + ".ParameterKey");
            if (key == null) {
                continue;
            }
            if (Boolean.parseBoolean(params.getFirst(parameter.prefix() + ".UsePreviousValue"))) {
                kept.add(key);
            } else {
                values.put(key, Objects.requireNonNullElse(params.getFirst(parameter.prefix() + ".ParameterValue"),
                        ""));
            }
        }
        return new ParameterOverrides(given, values, kept);
    }

    /** What an instance overrides after the request, of which it overrides {@code present} before. */
    Map<String, String> after(Map<String, String> present) {
        if (!given) {
            return present;
        }
        Map<String, String> overrides = new LinkedHashMap<>(values);
        kept.stream().filter(present::containsKey).forEach(name -> overrides.putIfAbsent(name, present.get(name)));
        return overrides;
    }

    /**
     * Those of {@code overrides} that name a parameter {@code template} declares: an update of the stack set can have
     * removed one.
     */
    static Map<String, String> declared(Map<String, String> overrides, String template) {
        if (overrides.isEmpty()) {
            return overrides;
        }
        JsonNode parameters;
        try {
            parameters = new CloudFormationTemplateParser(JacksonConfig.jsonMapper()).parse(template)
                    .path("Parameters");
        } catch (CloudFormationTemplateParser.TemplateFormatException e) {
            LOG.debugv("No parameter is overridden as the template does not parse: {0}", e.getMessage());
            return Map.of();
        }
        Map<String, String> declared = new LinkedHashMap<>(overrides);
        declared.keySet().removeIf(name -> !parameters.has(name));
        return declared;
    }
}
