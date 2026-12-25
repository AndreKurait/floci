package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/** The properties that identify a resource, by type, in the order of its schema, where a template gives all of them. */
final class CfnPrimaryIdentifiers {

    private static final Logger LOG = Logger.getLogger(CfnPrimaryIdentifiers.class);
    private static final String RESOURCE_NAME = "cloudformation/primary-identifiers.json";
    private static final Map<String, List<String>> PROPERTIES = load();

    private CfnPrimaryIdentifiers() {
    }

    /** Empty for a type that is given its identifier, or a part of it, as it is created. */
    static List<String> of(String resourceType) {
        return PROPERTIES.getOrDefault(resourceType, List.of());
    }

    private static Map<String, List<String>> load() {
        try (InputStream in = CfnPrimaryIdentifiers.class.getClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (in == null) {
                LOG.warnv("Resource {0} not found on classpath", RESOURCE_NAME);
                return Map.of();
            }
            return JacksonConfig.jsonMapper().readValue(in, new TypeReference<Map<String, List<String>>>() { });
        } catch (IOException | JacksonException e) {
            LOG.warnv(e, "Failed to load {0}", RESOURCE_NAME);
            return Map.of();
        }
    }
}
