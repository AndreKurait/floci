package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.appconfig.AppConfigDataService.LegacyConfiguration;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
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
import java.util.Map;

/**
 * The AWS AppConfig agent's local HTTP API, {@code GET /applications/{application}/environments/{environment}/
 * configurations/{profile}}, as a function with the agent layer calls it on {@code localhost:2772}. A relay in the
 * function's network namespace forwards that to this path with the function's token ({@link AppConfigAgentRegistry}),
 * which names the account and region its configuration is read in.
 *
 * <p>The response is the configuration as the agent returns it. For a feature flag profile, {@code flag=<key>}
 * returns that flag's attributes alone, several {@code flag} parameters return an object with one member per flag,
 * and {@code flag=<key>=<attribute>} returns an object holding that one attribute. An unknown flag is a 404.
 *
 * <p>Under IAM enforcement the agent reads as the function's execution role session, as the agent does with the
 * function's credentials: the session must be allowed {@code appconfig:StartConfigurationSession} and then
 * {@code appconfig:GetLatestConfiguration} on the configuration's ARN, by its identity, boundary and session policies
 * and the account's SCPs, with {@code lambda:SourceFunctionArn} naming the function. A function with no session, or
 * one refused either action, is answered 403 before anything is read; the configuration is read by the IDs the check
 * was made on.
 */
@Path("/_floci/appconfig-agent/{token}/applications/{application}/environments/{environment}/configurations/{profile}")
public class AppConfigAgentController {

    private static final String AGENT_CLIENT_ID = "floci-appconfig-agent";

    private static final String START_SESSION = "appconfig:StartConfigurationSession";
    private static final String GET_LATEST = "appconfig:GetLatestConfiguration";

    private final AppConfigAgentRegistry registry;
    private final AppConfigDataService data;
    private final AppConfigService appConfig;
    private final CallerCallAuthorizer authorizer;
    private final IamService iam;
    private final ObjectMapper objectMapper;

    @Inject
    public AppConfigAgentController(AppConfigAgentRegistry registry, AppConfigDataService data,
                                    AppConfigService appConfig, CallerCallAuthorizer authorizer, IamService iam,
                                    ObjectMapper objectMapper) {
        this.registry = registry;
        this.data = data;
        this.appConfig = appConfig;
        this.authorizer = authorizer;
        this.iam = iam;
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
            LegacyConfiguration configuration = authorizer.enforcementEnabled()
                    ? authorizedConfiguration(scope, application, environment, profile, accept)
                    : RequestScopes.callAs(scope.accountId(), scope.region(),
                            () -> data.getConfiguration(application, environment, profile, AGENT_CLIENT_ID, null,
                                    accept));
            if (configuration == null) {
                return Response.status(403).build();
            }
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

    /**
     * The configuration the function's execution role session may read, or null when it may not, under IAM
     * enforcement. The application, environment and profile are resolved to IDs once, both actions are decided as the
     * session on the configuration ARN those IDs give, and the configuration is read by those IDs alone, so a rename
     * or a re-create in between cannot serve another. A request naming no configuration is decided on the ARN its
     * identifiers give, and answered not found only when allowed.
     */
    private LegacyConfiguration authorizedConfiguration(AppConfigAgentRegistry.Scope scope, String application,
                                                        String environment, String profile, String accept) {
        String accessKeyId = scope.accessKeyId();
        String callerArn = accessKeyId == null ? null : iam.resolveCallerArn(accessKeyId).orElse(null);
        String callerAccount = accessKeyId == null ? null : iam.resolveAccountId(accessKeyId).orElse(null);
        if (callerArn == null || callerAccount == null) {
            return null;
        }
        String[] ids = RequestScopes.callAs(scope.accountId(), scope.region(), () -> {
            data.requireLegacyRequest(application, environment, profile, AGENT_CLIENT_ID, null);
            try {
                String applicationId = appConfig.resolveApplication(application).getId();
                return new String[] {applicationId, appConfig.resolveEnvironment(applicationId, environment).getId(),
                        appConfig.resolveConfigurationProfile(applicationId, profile).getId()};
            } catch (AwsException missing) {
                if (missing.getHttpStatus() != 404) {
                    throw missing;
                }
                return null;
            }
        });
        String arn = AwsArnUtils.Arn.of("appconfig", scope.region(), scope.accountId(),
                AppConfigResourceType.CONFIGURATION.resource(ids == null ? application : ids[0],
                        ids == null ? environment : ids[1], ids == null ? profile : ids[2])).toString();
        Map<String, List<String>> context = scope.functionArn() == null ? Map.of()
                : Map.of("lambda:SourceFunctionArn", List.of(scope.functionArn()));
        String partition = AwsRegions.partitionFor(scope.region());
        if (authorizer.authorizeWithResourceKeys(accessKeyId, callerAccount, callerArn, START_SESSION, arn, partition,
                context) != Decision.ALLOW
                || authorizer.authorizeWithResourceKeys(accessKeyId, callerAccount, callerArn, GET_LATEST, arn,
                partition, context) != Decision.ALLOW) {
            return null;
        }
        if (ids == null) {
            throw new AwsException("ResourceNotFoundException", "Configuration not found", 404);
        }
        return RequestScopes.callAs(scope.accountId(), scope.region(),
                () -> data.getConfigurationById(ids[0], ids[1], ids[2], null, accept));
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
