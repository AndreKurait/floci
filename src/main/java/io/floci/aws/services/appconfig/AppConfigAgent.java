package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.appconfig.AppConfigDataService.LegacyConfiguration;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * The AWS AppConfig agent's local HTTP API, {@code GET /applications/{application}/environments/{environment}/
 * configurations/{profile}}, as a function with the agent layer calls it on {@code localhost:2772}. The function's
 * Runtime API server serves it, to that function alone.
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
@ApplicationScoped
public class AppConfigAgent {

    /**
     * Whose agent answers: the account and region the function runs in, its ARN, and the access key ID of its
     * execution role's session, which the agent's reads are authorized as; null when the function runs with none.
     */
    public record Scope(String accountId, String region, String functionArn, String accessKeyId) {
    }

    /** The agent's response. */
    public record Answer(int status, Map<String, String> headers, byte[] body) {
        private static Answer error(int status, String message) {
            return new Answer(status, Map.of("Content-Type", "text/plain"), message.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final String AGENT_CLIENT_ID = "floci-appconfig-agent";

    private static final String START_SESSION = "appconfig:StartConfigurationSession";
    private static final String GET_LATEST = "appconfig:GetLatestConfiguration";

    private final AppConfigDataService data;
    private final AppConfigService appConfig;
    private final CallerCallAuthorizer authorizer;
    private final IamService iam;
    private final ObjectMapper objectMapper;

    @Inject
    public AppConfigAgent(AppConfigDataService data, AppConfigService appConfig, CallerCallAuthorizer authorizer,
                          IamService iam, ObjectMapper objectMapper) {
        this.data = data;
        this.appConfig = appConfig;
        this.authorizer = authorizer;
        this.iam = iam;
        this.objectMapper = objectMapper;
    }

    /** Answers {@code scope}'s function; {@code flags} are the request's {@code flag} parameters. */
    public Answer get(Scope scope, String application, String environment, String profile, List<String> flags,
                      String accept) {
        return RequestScopes.callAs(scope.accountId(), scope.region(), () -> {
            try {
                LegacyConfiguration configuration = authorizer.enforcementEnabled()
                        ? authorizedConfiguration(scope, application, environment, profile, accept)
                        : data.getConfiguration(application, environment, profile, AGENT_CLIENT_ID, null, accept);
                if (configuration == null) {
                    return Answer.error(403, "");
                }
                return new Answer(200, Map.of("Content-Type", configuration.contentType(),
                        "Configuration-Version", configuration.configurationVersion()),
                        flags.isEmpty() ? configuration.content() : selectFlags(configuration.content(), flags));
            } catch (FlagNotFound missing) {
                return Answer.error(404, missing.getMessage());
            } catch (AwsException failure) {
                return Answer.error(failure.getHttpStatus() == 404 ? 404 : 400, failure.getMessage());
            }
        });
    }

    /**
     * The configuration the function's execution role session may read, or null when it may not, under IAM
     * enforcement. The application, environment and profile are resolved to IDs once, both actions are decided as the
     * session on the configuration ARN those IDs give, and the configuration is read by those IDs alone, so a rename
     * or a re-create in between cannot serve another. A request naming no configuration is decided on the ARN its
     * identifiers give, and answered not found only when allowed.
     */
    private LegacyConfiguration authorizedConfiguration(Scope scope, String application, String environment,
                                                        String profile, String accept) {
        String accessKeyId = scope.accessKeyId();
        String callerArn = accessKeyId == null ? null : iam.resolveCallerArn(accessKeyId).orElse(null);
        String callerAccount = accessKeyId == null ? null : iam.resolveAccountId(accessKeyId).orElse(null);
        if (callerArn == null || callerAccount == null) {
            return null;
        }
        data.requireLegacyRequest(application, environment, profile, AGENT_CLIENT_ID, null);
        String[] ids = null;
        try {
            String applicationId = appConfig.resolveApplication(application).getId();
            ids = new String[] {applicationId, appConfig.resolveEnvironment(applicationId, environment).getId(),
                    appConfig.resolveConfigurationProfile(applicationId, profile).getId()};
        } catch (AwsException missing) {
            if (missing.getHttpStatus() != 404) {
                throw missing;
            }
        }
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
        return data.getConfigurationById(ids[0], ids[1], ids[2], null, accept);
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
