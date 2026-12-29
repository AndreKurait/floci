package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Masks the parameters a template declares with {@code NoEcho}: "If you set the NoEcho attribute to true,
 * CloudFormation returns the parameter value masked as asterisks for any calls that describe the stack or stack
 * events".
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/parameters-section-structure.html">Parameters</a>
 */
final class NoEchoParameters {

    /** Four of them whatever the value, as the {@code aws-emulator-evaluation-suite} records it from AWS. */
    static final String MASK = "****";

    private static final Logger LOG = Logger.getLogger(NoEchoParameters.class);

    private NoEchoParameters() {
    }

    /**
     * {@code values} as a description tells them, each masked that one of {@code templates} declares with
     * {@code NoEcho}. A stack has several while an update of it runs or was not undone, and its values can be those of
     * any. A template that can't be read masks them all.
     */
    static Map<String, String> masked(Map<String, String> values, String... templates) {
        if (values == null || values.isEmpty()) {
            return Map.of();
        }
        Set<String> hidden = new HashSet<>();
        for (String template : Arrays.stream(templates).filter(Objects::nonNull).distinct().toList()) {
            if (!canDeclareNoEcho(template)) {
                continue;
            }
            JsonNode declared;
            try {
                declared = new CloudFormationTemplateParser(JacksonConfig.jsonMapper()).parse(template)
                        .path("Parameters");
            } catch (CloudFormationTemplateParser.TemplateFormatException e) {
                LOG.debugv("All parameters are masked as their template does not parse: {0}", e.getMessage());
                hidden.addAll(values.keySet());
                continue;
            }
            declared.properties().stream().filter(parameter -> parameter.getValue().hasNonNull("NoEcho")
                            && JsonNodes.asBoolean(parameter.getValue().get("NoEcho"), true))
                    .forEach(parameter -> hidden.add(parameter.getKey()));
        }
        Map<String, String> told = new LinkedHashMap<>(values);
        told.replaceAll((name, value) -> hidden.contains(name) ? MASK : value);
        return told;
    }

    /** Spares the parsing of the other templates. A key can be written with escapes, too. */
    private static boolean canDeclareNoEcho(String template) {
        return template.contains("NoEcho") || template.contains("\\u") || template.contains("\\U")
                || template.contains("\\x");
    }
}
