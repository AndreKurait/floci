package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.appconfig.AppConfigDataService.LegacyConfiguration;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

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
 *
 * <p>The function's variables may name a role the agent assumes with those credentials, in this account or another:
 * {@code AWS_APPCONFIG_EXTENSION_ROLE_ARN} for every read, and the {@code credentials} of the manifest in
 * {@code AWS_APPCONFIG_EXTENSION_MANIFEST} for one configuration. The second is assumed as the first when both are
 * named, as the first is then the role the agent works with. The last one's account is the one read, and under
 * enforcement each has to let the one before it assume it and the last has to be allowed both actions.
 */
@ApplicationScoped
public class AppConfigAgent {

    /**
     * Whose agent answers: the account and region the function runs in, its ARN, the access key ID of its execution
     * role's session, which the agent's reads are authorized as, null when the function runs with none, and its
     * variables, which set the agent up.
     */
    public record Scope(String accountId, String region, String functionArn, String accessKeyId,
                        Map<String, String> variables) {
        public Scope {
            variables = variables == null ? Map.of() : variables;
        }

        public Scope(String accountId, String region, String functionArn, String accessKeyId) {
            this(accountId, region, functionArn, accessKeyId, Map.of());
        }
    }

    /** A role the agent assumes, with the external ID and the session name it gives for it, or null. */
    private record AssumedRole(String arn, String externalId, String sessionName) {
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
    private static final String ASSUME_ROLE = "sts:AssumeRole";

    private static final String ROLE_ARN = "AWS_APPCONFIG_EXTENSION_ROLE_ARN";
    private static final String ROLE_EXTERNAL_ID = "AWS_APPCONFIG_EXTENSION_ROLE_EXTERNAL_ID";
    private static final String ROLE_SESSION_NAME = "AWS_APPCONFIG_EXTENSION_ROLE_SESSION_NAME";
    private static final String MANIFEST = "AWS_APPCONFIG_EXTENSION_MANIFEST";

    private final AppConfigDataService data;
    private final AppConfigService appConfig;
    private final CallerCallAuthorizer authorizer;
    private final IamService iam;
    private final RoleAssumptionAuthorizer assumptions;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final ObjectMapper objectMapper;

    @Inject
    public AppConfigAgent(AppConfigDataService data, AppConfigService appConfig, CallerCallAuthorizer authorizer,
                          IamService iam, RoleAssumptionAuthorizer assumptions,
                          RoleResourceAccessAuthorizer roleAccess, ObjectMapper objectMapper) {
        this.data = data;
        this.appConfig = appConfig;
        this.authorizer = authorizer;
        this.iam = iam;
        this.assumptions = assumptions;
        this.roleAccess = roleAccess;
        this.objectMapper = objectMapper;
    }

    /** Answers {@code scope}'s function; {@code flags} are the request's {@code flag} parameters. */
    public Answer get(Scope scope, String application, String environment, String profile, List<String> flags,
                      String accept) {
        try {
            List<AssumedRole> roles = assumedRoles(scope.variables(), application, environment, profile);
            String account = roles.isEmpty() ? scope.accountId() : AwsArnUtils.parse(roles.getLast().arn()).accountId();
            LegacyConfiguration configuration = RequestScopes.callAs(account, scope.region(), () ->
                    authorizer.enforcementEnabled()
                            ? authorizedConfiguration(scope, roles, account, application, environment, profile, accept)
                            : data.getConfiguration(application, environment, profile, AGENT_CLIENT_ID, null, accept));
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
    }

    /**
     * The roles the agent assumes one after the other to read this configuration, the last of which reads it: the one
     * for every read, then the one the manifest has for this configuration, by the names or IDs the request gives.
     * None when the function's own role reads it. A manifest kept in a file or in AppConfig is not read.
     */
    private List<AssumedRole> assumedRoles(Map<String, String> variables, String application, String environment,
                                           String profile) {
        List<AssumedRole> roles = new ArrayList<>();
        addRole(roles, variables.get(ROLE_ARN), variables.get(ROLE_EXTERNAL_ID), variables.get(ROLE_SESSION_NAME));
        String manifest = variables.get(MANIFEST);
        if (manifest != null && manifest.stripLeading().startsWith("{")) {
            JsonNode credentials;
            try {
                credentials = objectMapper.readTree(manifest)
                        .path(application + ":" + environment + ":" + profile).path("credentials");
            } catch (JacksonException notJson) {
                throw new AwsException("BadRequestException", MANIFEST + " is not a JSON document", 400);
            }
            addRole(roles, JsonNodes.asText(credentials.path("roleArn"), null),
                    JsonNodes.asText(credentials.path("roleExternalId"), null),
                    JsonNodes.asText(credentials.path("roleSessionName"), null));
        }
        return roles;
    }

    private static void addRole(List<AssumedRole> roles, String arn, String externalId, String sessionName) {
        if (arn == null || arn.isBlank()) {
            return;
        }
        if (!AwsArnUtils.isArnFor(arn, "iam", "role")) {
            throw new AwsException("ValidationError", arn + " is not the ARN of a role", 400);
        }
        roles.add(new AssumedRole(arn, externalId, sessionName));
    }

    /**
     * The configuration of {@code account} the function's execution role session, or the last of {@code roles} it
     * assumes, may read, or null when it may not, under IAM enforcement. The application, environment and profile are
     * resolved to IDs once, both actions are decided on the configuration ARN those IDs give, and the configuration is
     * read by those IDs alone, so a rename or a re-create in between cannot serve another. A request naming no
     * configuration is decided on the ARN its identifiers give, and answered not found only when allowed.
     */
    private LegacyConfiguration authorizedConfiguration(Scope scope, List<AssumedRole> roles, String account,
                                                        String application, String environment, String profile,
                                                        String accept) {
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
        String arn = AwsArnUtils.Arn.of("appconfig", scope.region(), account,
                AppConfigResourceType.CONFIGURATION.resource(ids == null ? application : ids[0],
                        ids == null ? environment : ids[1], ids == null ? profile : ids[2])).toString();
        Map<String, List<String>> context = scope.functionArn() == null ? Map.of()
                : Map.of("lambda:SourceFunctionArn", List.of(scope.functionArn()));
        String partition = AwsRegions.partitionFor(scope.region());
        boolean allowed = roles.isEmpty()
                ? Stream.of(START_SESSION, GET_LATEST).allMatch(action -> authorizer.authorizeWithResourceKeys(
                        accessKeyId, callerAccount, callerArn, action, arn, partition, context) == Decision.ALLOW)
                : mayReadAs(roles, iam.resolveCallerArns(accessKeyId), arn, scope.region(), context);
        if (!allowed) {
            return null;
        }
        if (ids == null) {
            throw new AwsException("ResourceNotFoundException", "Configuration not found", 404);
        }
        Caller reader = roles.isEmpty()
                ? Caller.session(iam.resolveCallerContext(accessKeyId), iam.resolveCallerArns(accessKeyId).orElse(null))
                : Caller.role(roles.getLast().arn());
        return data.getConfigurationById(ids[0], ids[1], ids[2], null, accept, reader);
    }

    /**
     * Whether {@code function}, the session of the function's execution role, may assume the first of {@code roles},
     * each of them the next, and the last read {@code configuration}. Only the first request is signed with the
     * function's own credentials, so it alone has the principal keys of that session, as a read without a role has
     * them, and the keys {@code functionKeys}.
     */
    private boolean mayReadAs(List<AssumedRole> roles, Optional<CallerArns> function, String configuration,
                              String region, Map<String, List<String>> functionKeys) {
        if (function.isEmpty()) {
            return false;
        }
        String caller = null;
        for (AssumedRole role : roles) {
            Map<String, List<String>> keys = new HashMap<>(caller == null ? functionKeys : Map.of());
            putGiven(keys, "sts:ExternalId", role.externalId());
            putGiven(keys, "sts:RoleSessionName", role.sessionName());
            Optional<String> refusal = caller == null
                    ? assumptions.sessionRefusal(function.get(), ASSUME_ROLE, role.arn(), region, keys)
                    : assumptions.refusal(caller, ASSUME_ROLE, role.arn(), region, keys);
            if (refusal.isPresent()) {
                return false;
            }
            caller = role.arn();
        }
        String reader = caller;
        return Stream.of(START_SESSION, GET_LATEST).allMatch(action -> roleAccess.failClosedResourceRefusal(
                reader, action, configuration, region, Map.of()).isEmpty());
    }

    private static void putGiven(Map<String, List<String>> keys, String key, String value) {
        if (value != null && !value.isBlank()) {
            keys.put(key, List.of(value));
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
