package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.appconfig.AppConfigDataService.LegacyConfiguration;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The AWS AppConfig agent's local HTTP API, {@code GET /applications/{application}/environments/{environment}/
 * configurations/{profile}}, as a function with the agent layer calls it on {@code localhost:2772}. A relay in the
 * function's network namespace forwards that to this path with the function's token ({@link AppConfigAgentRegistry}),
 * which names the account and region its configuration is read in.
 *
 * <p>The response is the configuration as the agent returns it. For a feature flag profile, {@code flag=<key>}
 * returns that flag's attributes alone, several {@code flag} parameters return an object with one member per flag,
 * and {@code flag=<key>=<attribute>} returns an object holding that one attribute. An unknown flag is a 404.
 */
@Path("/_floci/appconfig-agent/{token}/applications/{application}/environments/{environment}/configurations/{profile}")
public class AppConfigAgentController {

    private static final String AGENT_CLIENT_ID = "floci-appconfig-agent";

    private final AppConfigAgentRegistry registry;
    private final AppConfigDataService data;
    private final ObjectMapper objectMapper;

    @Inject
    public AppConfigAgentController(AppConfigAgentRegistry registry, AppConfigDataService data,
                                    ObjectMapper objectMapper) {
        this.registry = registry;
        this.data = data;
        this.objectMapper = objectMapper;
    }

    @GET
    public Response get(@PathParam("token") String token, @PathParam("application") String application,
                        @PathParam("environment") String environment, @PathParam("profile") String profile,
                        @QueryParam("flag") List<String> flags, @HeaderParam("Accept") String accept) {
        AppConfigAgentRegistry.Scope scope = registry.find(token).orElse(null);
        if (scope == null) {
            return Response.status(404).entity("No AppConfig agent is serving this function").type(MediaType.TEXT_PLAIN).build();
        }
        try {
            LegacyConfiguration configuration = RequestScopes.callAs(scope.accountId(), scope.region(),
                    () -> data.getConfiguration(application, environment, profile, AGENT_CLIENT_ID, null, accept));
            byte[] body = flags == null || flags.isEmpty() ? configuration.content()
                    : selectFlags(configuration.content(), flags);
            return Response.ok(body).type(configuration.contentType()).header("Configuration-Version",
                    configuration.configurationVersion()).build();
        } catch (FlagNotFound missing) {
            return Response.status(404).entity(missing.getMessage()).type(MediaType.TEXT_PLAIN).build();
        } catch (AwsException failure) {
            int status = failure.getHttpStatus() == 404 ? 404 : 400;
            return Response.status(status).entity(failure.getMessage()).type(MediaType.TEXT_PLAIN).build();
        }
    }

    private byte[] selectFlags(byte[] content, List<String> requested) {
        JsonNode document;
        try {
            document = objectMapper.readTree(content);
        } catch (RuntimeException notJson) {
            throw new FlagNotFound("The configuration is not a feature flag document");
        }
        if (document == null || !document.isObject()) {
            throw new FlagNotFound("The configuration is not a feature flag document");
        }
        ObjectNode selected = objectMapper.createObjectNode();
        for (String raw : requested) {
            // An attribute selection is written key=attribute; a client may have percent-encoded its equals sign.
            String request = raw.indexOf('=') < 0 && raw.contains("%") ? URLDecoder.decode(raw, StandardCharsets.UTF_8) : raw;
            int equals = request.indexOf('=');
            String key = equals < 0 ? request : request.substring(0, equals);
            JsonNode flag = document.get(key);
            if (flag == null) {
                throw new FlagNotFound("Flag '" + key + "' was not found in the configuration");
            }
            if (equals < 0) {
                selected.set(key, flag);
            } else {
                String attribute = request.substring(equals + 1);
                JsonNode value = flag.get(attribute);
                if (value == null) {
                    throw new FlagNotFound("Attribute '" + attribute + "' of flag '" + key + "' was not found");
                }
                ObjectNode only = objectMapper.createObjectNode();
                only.set(attribute, value);
                selected.set(key, only);
            }
        }
        // One flag asked for by its key is answered with its own attributes, not wrapped in its name.
        JsonNode answer = selected.size() == 1 && requested.size() == 1 ? selected.properties().iterator().next().getValue()
                : selected;
        return answer.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** A requested flag or attribute the configuration does not hold. */
    private static final class FlagNotFound extends RuntimeException {
        FlagNotFound(String message) {
            super(message);
        }
    }
}
