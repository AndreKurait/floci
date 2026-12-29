package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.appconfig.model.Application;
import io.floci.aws.services.appconfig.model.ConfigurationContent;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.ConfigurationSession;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.core.storage.StorageBackend;
import io.smallrye.common.annotation.Identifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@ApplicationScoped
public class AppConfigDataService {
    private static final Logger LOG = Logger.getLogger(AppConfigDataService.class);

    private final StorageBackend<String, ConfigurationSession> sessionStore;
    private final AppConfigService appConfigService;
    private final ObjectMapper objectMapper;
    private final RegionResolver regions;
    private final Clock clock;

    public AppConfigDataService(StorageFactory storageFactory, AppConfigService appConfigService,
                                ObjectMapper objectMapper, RegionResolver regions) {
        this(storageFactory, appConfigService, objectMapper, regions, Clock.systemUTC());
    }

    /**
     * As above, with {@code clock} timing the poll interval a session requires: the system clock, which a test
     * can stand in for to pass an interval without waiting it out.
     */
    @Inject
    public AppConfigDataService(StorageFactory storageFactory, AppConfigService appConfigService,
                                ObjectMapper objectMapper, RegionResolver regions,
                                @Identifier("appconfigdata") Clock clock) {
        this.sessionStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfigdata", "appconfigdata-sessions.json", new TypeReference<>() {});
        this.appConfigService = appConfigService;
        this.objectMapper = objectMapper;
        this.regions = regions;
        this.clock = clock;
    }

    /**
     * The ARN of the configuration the caller's session of that token is on, in the Region, which IAM checks the
     * session's {@code GetLatestConfiguration} on; empty for a token that names no session.
     */
    public Optional<String> configurationArn(String token, String region) {
        return token == null ? Optional.empty() : sessionStore.get(token).map(session -> regions.buildArn("appconfig",
                region, AppConfigResourceType.CONFIGURATION.resource(session.getApplicationId(),
                        session.getEnvironmentId(), session.getConfigurationProfileId())));
    }

    public String startConfigurationSession(Map<String, Object> request) {
        return startConfigurationSession(request, null);
    }

    /**
     * Starts a session on the resources the request's identifiers named for IAM, when {@code pins} are given: the
     * session stores their IDs, so a rename, or a delete and re-create under the same name, between the IAM decision
     * and the handler cannot move it to another resource.
     */
    public String startConfigurationSession(Map<String, Object> request, AppConfigService.Pins pins) {
        String appId = (String) request.get("ApplicationIdentifier");
        String envId = (String) request.get("EnvironmentIdentifier");
        String profileId = (String) request.get("ConfigurationProfileIdentifier");

        requireIdentifier(appId, "ApplicationIdentifier");
        requireIdentifier(envId, "EnvironmentIdentifier");
        requireIdentifier(profileId, "ConfigurationProfileIdentifier");

        // Like AWS, each identifier is either the resource's ID or its name.
        String applicationIdentifier = appId;
        Application application = resource("Application", "ApplicationIdentifier", appId,
                identifier -> appConfigService.getApplicationPinned(identifier, pins));
        Environment environment = resource("Environment", "EnvironmentIdentifier", envId,
                identifier -> appConfigService.resolveEnvironment(application.getId(), applicationIdentifier,
                        identifier, pins));
        ConfigurationProfile profile = resource("ConfigurationProfile", "ConfigurationProfileIdentifier", profileId,
                identifier -> appConfigService.resolveConfigurationProfile(application.getId(), applicationIdentifier,
                        identifier, pins));
        appId = application.getId();
        envId = environment.getId();
        profileId = profile.getId();

        ConfigurationSession session = new ConfigurationSession();
        session.setId(UUID.randomUUID().toString());
        session.setApplicationId(appId);
        session.setEnvironmentId(envId);
        session.setConfigurationProfileId(profileId);
        int pollInterval = parsePollInterval(request.getOrDefault("RequiredMinimumPollIntervalInSeconds", 15));
        session.setRequiredMinimumPollIntervalInSeconds(pollInterval);
        session.setPollIntervalRequired(request.containsKey("RequiredMinimumPollIntervalInSeconds"));
        session.setCurrentToken(UUID.randomUUID().toString());

        sessionStore.put(session.getCurrentToken(), session);
        LOG.infov("Started AppConfigData session {0} for app {1}, env {2}, profile {3}", session.getId(), appId, envId, profileId);
        return session.getCurrentToken();
    }

    private static int parsePollInterval(Object value) {
        if (!(value instanceof Number)) {
            throw invalidPollInterval();
        }
        try {
            long interval = new BigDecimal(value.toString()).longValueExact();
            if (interval < 15 || interval > 86400) {
                throw invalidPollInterval();
            }
            return (int) interval;
        } catch (NumberFormatException | ArithmeticException e) {
            throw invalidPollInterval();
        }
    }

    private static void requireIdentifier(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new AwsException("BadRequestException", name + " is required", 400);
        }
    }

    /**
     * A token a served poll of a session that requires a poll interval handed back, presented before that interval
     * has passed: refused as AWS refuses it, without spending the token.
     */
    private static AwsException pollIntervalNotSatisfied() {
        return new AwsException("BadRequestException", "Request too early", 400, Map.of(
                "Reason", "InvalidParameters",
                "Details", Map.of("InvalidParameters",
                        Map.of("ConfigurationToken", Map.of("Problem", "PollIntervalNotSatisfied")))));
    }

    private static AwsException invalidPollInterval() {
        return new AwsException("BadRequestException",
                "RequiredMinimumPollIntervalInSeconds must be an integer between 15 and 86400", 400);
    }

    private static <T> T resource(String type, String parameter, String identifier, Function<String, T> lookup) {
        try {
            return lookup.apply(identifier);
        } catch (AwsException error) {
            if ("ResourceNotFoundException".equals(error.getErrorCode())) {
                throw new AwsException(error.getErrorCode(), error.getMessage(), error.getHttpStatus(),
                        Map.of("ResourceType", type, "ReferencedBy", Map.of(parameter, identifier)));
            }
            throw error;
        }
    }

    public ConfigurationData getLatestConfiguration(String token) {
        return getLatestConfiguration(token, null);
    }

    /** The resource a valid token names, without consuming the token or changing its session. */
    Map<String, String> configurationForToken(String token) {
        ConfigurationSession session = sessionStore.get(token)
                .orElseThrow(() -> new AwsException("BadRequestException", "Invalid configuration token", 400));
        synchronized (session) {
            if (!token.equals(session.getCurrentToken())) {
                throw new AwsException("BadRequestException", "Invalid configuration token", 400);
            }
            return Map.of("ApplicationId", session.getApplicationId(), "EnvironmentId", session.getEnvironmentId(),
                    "ConfigurationProfileId", session.getConfigurationProfileId());
        }
    }

    /** {@code accept} is the caller's Accept header: the AppConfig Agent asks for Ion to evaluate variant flags itself. */
    public ConfigurationData getLatestConfiguration(String token, String accept) {
        return getLatestConfiguration(token, accept, null);
    }

    /**
     * {@link #getLatestConfiguration(String, String)} for {@code caller}, who has AppConfig decrypt what a deployment
     * with a customer managed key serves. A caller refused that keeps the token.
     */
    public ConfigurationData getLatestConfiguration(String token, String accept, Caller caller) {
        ConfigurationSession session = sessionStore.get(token)
                .orElseThrow(() -> new AwsException("BadRequestException", "Invalid configuration token", 400));
        synchronized (session) {
            if (!token.equals(session.getCurrentToken())) {
                throw new AwsException("BadRequestException", "Invalid configuration token", 400);
            }
            if (session.isPollIntervalRequired() && clock.millis() < session.getCurrentTokenNotBeforeEpochMillis()) {
                throw pollIntervalNotSatisfied();
            }
            return pollConfiguration(session, token, accept, caller);
        }
    }

    private ConfigurationData pollConfiguration(ConfigurationSession session, String token, String accept,
                                                Caller caller) {
        // The IDs the session stored, as IDs: an ID is never read as the name of another resource.
        resource("Configuration", "ConfigurationToken", token, ignored -> {
            appConfigService.findApplication(session.getApplicationId())
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Application not found", 404));
            appConfigService.findEnvironment(session.getEnvironmentId())
                    .filter(value -> session.getApplicationId().equals(value.getApplicationId()))
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Environment not found", 404));
            return null;
        });

        int pollInterval = normalizePollInterval(session.getRequiredMinimumPollIntervalInSeconds());
        session.setRequiredMinimumPollIntervalInSeconds(pollInterval);

        String activeVersion = appConfigService.getActiveVersion(session.getApplicationId(), session.getEnvironmentId(),
                session.getConfigurationProfileId(), caller);
        appConfigService.configurationRead(session.getEnvironmentId(), session.getConfigurationProfileId());
        boolean changed = activeVersion != null && !activeVersion.equals(session.getLastConfigurationVersion());

        ConfigurationContent version = null;
        HostedConfigurationVersion hosted = null;
        ConfigurationProfile profile = null;
        if (activeVersion != null) {
            try {
                profile = appConfigService.findConfigurationProfile(session.getConfigurationProfileId())
                        .filter(value -> session.getApplicationId().equals(value.getApplicationId()))
                        .orElseThrow(() -> new AwsException(
                                "ResourceNotFoundException", "Configuration profile not found", 404));
                if (AppConfigS3Source.matches(profile)) {
                    version = configurationContent(profile, activeVersion);
                } else {
                    hosted = appConfigService.requireDeployedVersion(profile, activeVersion);
                    version = new ConfigurationContent(hosted.getContent(), hosted.getContentType());
                }
                if (version != null && changed) {
                    session.setLastConfigurationVersion(activeVersion);
                }
            } catch (AwsException e) {
                if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                    throw e;
                }
                LOG.warnv("Active version {0} not found for session {1}", activeVersion, session.getId());
            }
        }

        String nextToken = UUID.randomUUID().toString();
        session.setCurrentToken(nextToken);
        // The interval a session requires binds the token this poll hands back, from now.
        session.setCurrentTokenNotBeforeEpochMillis(session.isPollIntervalRequired()
                ? clock.millis() + TimeUnit.SECONDS.toMillis(pollInterval) : 0);
        sessionStore.delete(token);
        sessionStore.put(nextToken, session);

        byte[] content = new byte[0];
        String contentType = "application/octet-stream";
        if (version != null) {
            ResolvedContent resolved = resolveContent(profile, version, accept);
            if (changed) {
                content = resolved.bytes();
            }
            contentType = resolved.contentType();
        }
        String configurationVersion = version != null && changed ? activeVersion : "";
        if (hosted != null && changed) {
            configurationVersion = Integer.toString(hosted.getVersionNumber());
        }
        String versionLabel = profile != null && AppConfigS3Source.matches(profile)
                ? null : configurationVersion;
        if (hosted != null) {
            versionLabel = changed ? hosted.getVersionLabel() : null;
        }

        return new ConfigurationData(content, contentType, configurationVersion, versionLabel, nextToken,
                pollInterval);
    }

    public LegacyConfiguration getConfiguration(String application, String environment, String configuration,
                                                 String clientId, String clientVersion, String accept) {
        requireLegacyRequest(application, environment, configuration, clientId, clientVersion);
        Application app = appConfigService.resolveApplication(application);
        Environment env;
        try {
            env = appConfigService.resolveEnvironment(app.getId(), environment);
        } catch (AwsException e) {
            throw missingEnvironment(e);
        }
        ConfigurationProfile profile = appConfigService.resolveConfigurationProfile(app.getId(), configuration);
        return legacyConfiguration(env, profile, clientVersion, accept, null);
    }

    /**
     * {@link #getConfiguration} for {@code caller}, and for the application, environment and profile IDs the request
     * already resolved (for IAM): looked up as IDs only, so a rename or a delete and re-create in between cannot serve
     * another application's configuration. The caller has run {@link #requireLegacyRequest}.
     */
    public LegacyConfiguration getConfigurationById(String applicationId, String environmentId, String profileId,
                                                     String clientVersion, String accept, Caller caller) {
        Application app = appConfigService.findApplication(applicationId)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Application not found", 404));
        Environment env = appConfigService.findEnvironment(environmentId)
                .filter(value -> app.getId().equals(value.getApplicationId()))
                .orElseThrow(() -> missingEnvironment(
                        new AwsException("ResourceNotFoundException", "Environment not found", 404)));
        ConfigurationProfile profile = appConfigService.findConfigurationProfile(profileId)
                .filter(value -> app.getId().equals(value.getApplicationId()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Configuration profile not found", 404));
        return legacyConfiguration(env, profile, clientVersion, accept, caller);
    }

    /** The checks GetConfiguration makes of what the caller wrote, before anything is looked up. */
    public void requireLegacyRequest(String application, String environment, String configuration, String clientId,
                                     String clientVersion) {
        for (String identifier : new String[]{application, environment, configuration, clientId}) {
            requireIdentifier(identifier, "Configuration identifier or client_id");
            if (identifier.length() > 64) {
                throw new AwsException("BadRequestException", "Identifiers must not exceed 64 characters", 400);
            }
        }
        if (clientVersion != null && (clientVersion.isEmpty() || clientVersion.length() > 1024)) {
            throw new AwsException("BadRequestException", "Invalid client_configuration_version", 400);
        }
    }

    /**
     * AWS answers a missing environment as it does an undeployed one; an unknown application or profile stays
     * ResourceNotFoundException. Other failures pass through.
     */
    public static AwsException missingEnvironment(AwsException failure) {
        return "ResourceNotFoundException".equals(failure.getErrorCode())
                ? new AwsException("BadRequestException", failure.getMessage(), 400) : failure;
    }

    private LegacyConfiguration legacyConfiguration(Environment env, ConfigurationProfile profile,
                                                    String clientVersion, String accept, Caller caller) {
        String active = appConfigService.getActiveVersion(profile.getApplicationId(), env.getId(), profile.getId(),
                caller);
        if (active == null) {
            throw new AwsException("BadRequestException", "No configuration is deployed", 400);
        }
        appConfigService.configurationRead(env.getId(), profile.getId());
        ConfigurationContent version = configurationContent(profile, active);
        if (active.equals(clientVersion)) {
            return new LegacyConfiguration(new byte[0], version.contentType(), active, AppConfigS3Source.matches(profile));
        }
        ResolvedContent content = resolveContent(profile, version, accept);
        return new LegacyConfiguration(content.bytes(), content.contentType(), active, AppConfigS3Source.matches(profile));
    }

    private ConfigurationContent configurationContent(ConfigurationProfile profile, String version) {
        if (AppConfigS3Source.matches(profile)) {
            return appConfigService.getS3ConfigurationContent(profile.getApplicationId(), profile.getId(), version);
        }
        HostedConfigurationVersion hosted = appConfigService.requireDeployedVersion(profile, version);
        return new ConfigurationContent(hosted.getContent(), hosted.getContentType());
    }

    private ResolvedContent resolveContent(ConfigurationProfile profile, ConfigurationContent version,
                                           String accept) {
        if (!"AWS.AppConfig.FeatureFlags".equals(profile.getType())) {
            return new ResolvedContent(version.content(), version.contentType());
        }
        // As AWS does: a caller that accepts Ion gets variant flags whole, to evaluate against its own context.
        if (acceptsFeatureFlagIon(accept) && FeatureFlagIonEncoder.hasVariants(version.content(), objectMapper)) {
            byte[] ion = FeatureFlagIonEncoder.encode(version.content(), objectMapper);
            if (ion != null) {
                return new ResolvedContent(ion, FeatureFlagIonEncoder.CONTENT_TYPE);
            }
            LOG.warnv("Feature flag profile {0} has variants Floci cannot encode as Ion; returning the stored JSON",
                    profile.getId());
        }
        return new ResolvedContent(transformFeatureFlags(version.content(), objectMapper),
                version.contentType());
    }

    static boolean acceptsFeatureFlagIon(String accept) {
        if (accept == null) {
            return false;
        }
        for (String range : accept.split(",")) {
            String[] parts = range.split(";");
            if (!"application/ion".equalsIgnoreCase(parts[0].trim())) {
                continue;
            }
            boolean featureFlags = false;
            boolean acceptable = true;
            for (int i = 1; i < parts.length; i++) {
                String[] parameter = parts[i].trim().split("=", 2);
                if (parameter.length != 2) {
                    continue;
                }
                String name = parameter[0].trim();
                String value = parameter[1].trim();
                if (name.equalsIgnoreCase("type")) {
                    featureFlags = "AWS.AppConfig.FeatureFlags".equalsIgnoreCase(parameterValue(value));
                } else if (name.equalsIgnoreCase("q")) {
                    acceptable = !value.matches("0(\\.0+)?");
                }
            }
            if (featureFlags && acceptable) {
                return true;
            }
        }
        return false;
    }

    /**
     * A media-type parameter value as RFC 9110 section 5.6.6 defines it: a token as is, or a quoted-string without its
     * DQUOTEs and with each quoted-pair read as the character after its backslash (section 5.6.4). {@code null} for a
     * quoted-string with no closing DQUOTE or with anything after it.
     */
    private static String parameterValue(String value) {
        if (!value.startsWith("\"")) {
            return value;
        }
        StringBuilder unquoted = new StringBuilder();
        boolean escaped = false;
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                unquoted.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return i == value.length() - 1 ? unquoted.toString() : null;
            } else {
                unquoted.append(c);
            }
        }
        return null;
    }

    static byte[] transformFeatureFlags(byte[] content, ObjectMapper objectMapper) {
        if (content == null || content.length == 0) {
            return content;
        }
        try {
            JsonNode document = objectMapper.readTree(content);
            if (document == null || !document.isObject()) {
                return content;
            }
            JsonNode values = document.get("values");
            if (values == null || !values.isObject()) {
                return content;
            }

            ObjectNode retrieval = objectMapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = values.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                // Multi-variant feature flags require context evaluation and Amazon Ion output, which only a
                // caller that accepts Ion gets; preserve the stored bytes for any other.
                ObjectNode flag = retrievalFlag(entry.getValue());
                if (flag == null) {
                    return content;
                }
                retrieval.set(entry.getKey(), flag);
            }
            return objectMapper.writeValueAsBytes(retrieval);
        } catch (JacksonException e) {
            LOG.debugv(e, "Could not convert AppConfig feature flags to retrieval format");
            return content;
        }
    }

    /**
     * A basic flag's value in the retrieval-time format: only {@code enabled} if it is off, else its attributes too.
     * {@code null} for a flag with variants or one that is not a valid basic flag.
     */
    static ObjectNode retrievalFlag(JsonNode definition) {
        if (!definition.isObject() || definition.has("_variants")) {
            return null;
        }
        JsonNode enabled = definition.get("enabled");
        if (enabled == null || !enabled.isBoolean()) {
            return null;
        }
        if (!enabled.booleanValue(false)) {
            return JsonNodeFactory.instance.objectNode().put("enabled", false);
        }
        ObjectNode flag = (ObjectNode) definition.deepCopy();
        flag.remove("_createdAt");
        flag.remove("_updatedAt");
        return flag;
    }

    static int normalizePollInterval(int interval) {
        return interval >= 15 && interval <= 86400 ? interval : 15;
    }

    private record ResolvedContent(byte[] bytes, String contentType) {}

    public record LegacyConfiguration(byte[] content, String contentType, String configurationVersion,
                                      boolean s3Source) {
        public LegacyConfiguration(byte[] content, String contentType, String configurationVersion) {
            this(content, contentType, configurationVersion, false);
        }
    }

    public record ConfigurationData(byte[] content, String contentType, String configurationVersion, String versionLabel,
                                    String nextPollConfigurationToken, int nextPollIntervalInSeconds) {
        public ConfigurationData(byte[] content, String contentType, String versionLabel,
                                 String nextPollConfigurationToken, int nextPollIntervalInSeconds) {
            this(content, contentType, "", versionLabel, nextPollConfigurationToken, nextPollIntervalInSeconds);
        }
    }
}
