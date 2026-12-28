package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.opensearch.model.Domain;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The settings of a domain that Floci checks, keeps and reports, and that change nothing about the domain's container.
 * Each is held under its member of {@code CreateDomain}, in the shape the API's model gives it.
 */
final class OpenSearchSettings {

    static final String LOG_PUBLISHING = "LogPublishingOptions";
    static final String COGNITO = "CognitoOptions";
    static final String ENABLED = "Enabled";
    static final String LOG_GROUP_ARN = "CloudWatchLogsLogGroupArn";
    static final String USER_POOL_ID = "UserPoolId";
    static final String IDENTITY_POOL_ID = "IdentityPoolId";
    static final String ROLE_ARN = "RoleArn";
    private static final String AUDIT_LOGS = "AUDIT_LOGS";
    private static final String SNAPSHOTS = "SnapshotOptions";
    private static final String SNAPSHOT_HOUR = "AutomatedSnapshotStartHour";
    private static final String SNAPSHOT_PAUSE = "AutomatedSnapshotPauseOptions";
    private static final String START_TIME = "StartTime";
    private static final String END_TIME = "EndTime";
    private static final String AI_ML = "AIMLOptions";
    private static final String QUERY_GENERATION = "NaturalLanguageQueryGenerationOptions";
    private static final String DESIRED_STATE = "DesiredState";
    private static final String ENGINE_MODE = "EngineMode";
    /** "The maximum allowed duration between StartTime and EndTime is 3 days" (API reference). */
    private static final Duration LONGEST_PAUSE = Duration.ofDays(3);

    /** Reads a value of the request as the model has it, or refuses it; {@code member} names it for the refusal. */
    @FunctionalInterface
    private interface Shape {
        JsonNode read(String member, JsonNode value);
    }

    private static final Map<String, Shape> SHAPES = Map.of(
            LOG_PUBLISHING, OpenSearchSettings::logTypes,
            COGNITO, structure(Map.of(ENABLED, OpenSearchSettings::flag,
                    USER_POOL_ID, text("[\\w-]+_[0-9a-zA-Z]+", 55),
                    IDENTITY_POOL_ID, text("[\\w-]+:[0-9a-f-]+", 55),
                    ROLE_ARN, text("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::[0-9]+:role/.*", 2048))),
            SNAPSHOTS, structure(Map.of(SNAPSHOT_HOUR, OpenSearchSettings::hour)),
            SNAPSHOT_PAUSE, OpenSearchSettings::snapshotPause,
            AI_ML, structure(Map.of(
                    QUERY_GENERATION, structure(Map.of(DESIRED_STATE, oneOf("ENABLED", "DISABLED"))),
                    "S3VectorsEngine", structure(Map.of(ENABLED, OpenSearchSettings::flag)),
                    "ServerlessVectorAcceleration", structure(Map.of(ENABLED, OpenSearchSettings::flag)))),
            "DeploymentStrategyOptions", structure(Map.of("DeploymentStrategy", oneOf("Default", "CapacityOptimized")),
                    "DeploymentStrategy"),
            "UseCase", oneOf("SEARCH", "VECTOR", "OBSERVABILITY", "MIXED"),
            ENGINE_MODE, oneOf("GENERAL", "OPTIMIZED"));
    private static final Shape LOG_OPTION = structure(Map.of(LOG_GROUP_ARN, text(".*", 2048),
            ENABLED, OpenSearchSettings::flag));
    private static final Set<String> LOG_TYPES =
            Set.of("INDEX_SLOW_LOGS", "SEARCH_SLOW_LOGS", "ES_APPLICATION_LOGS", AUDIT_LOGS);

    private OpenSearchSettings() {
    }

    /** Those {@code request} gives, each checked against the API's model. */
    static Map<String, JsonNode> of(JsonNode request) {
        Map<String, JsonNode> settings = new TreeMap<>();
        SHAPES.forEach((name, shape) -> {
            if (request.hasNonNull(name)) {
                settings.put(name, shape.read(name, request.get(name)));
            }
        });
        return settings;
    }

    /**
     * {@code current} with what {@code supplied} gives: a member of a structure that the request leaves out stays, and
     * so does a log type it does not name.
     *
     * @throws AwsException {@code ValidationException} when what comes out lacks a member that a setting it turns on
     *         needs, or changes the engine mode, which AWS fixes when the domain is created
     */
    static Map<String, JsonNode> merged(Map<String, JsonNode> current, Map<String, JsonNode> supplied, boolean create) {
        Map<String, JsonNode> merged = new TreeMap<>(current);
        supplied.forEach((name, value) -> merged.merge(name, value,
                (before, given) -> SNAPSHOT_PAUSE.equals(name) ? given : with(before, given)));
        merged.getOrDefault(LOG_PUBLISHING, JsonNodeFactory.instance.objectNode()).properties().forEach(type -> {
            if (enabled(type.getValue()) && !type.getValue().has(LOG_GROUP_ARN)) {
                throw invalid(LOG_PUBLISHING + "." + type.getKey() + "." + LOG_GROUP_ARN
                        + " is required when the log type is enabled.");
            }
        });
        JsonNode cognito = merged.get(COGNITO);
        if (enabled(cognito)) {
            for (String member : List.of(USER_POOL_ID, IDENTITY_POOL_ID, ROLE_ARN)) {
                if (!cognito.has(member)) {
                    throw invalid(COGNITO + "." + member + " is required when " + ENABLED + " is true.");
                }
            }
        }
        if (!create && supplied.containsKey(ENGINE_MODE) && !engineMode(current).equals(engineMode(supplied))) {
            throw invalid("The engine mode of a domain cannot be changed after the domain is created.");
        }
        return merged;
    }

    static boolean enabled(JsonNode setting) {
        return setting != null && JsonNodes.asBoolean(setting.path(ENABLED), false);
    }

    /**
     * What {@code DescribeDomain} reports of them, with the defaults AWS documents: Cognito authentication off and the
     * daily snapshot at 0 hours. One without a documented default is left out until it is given.
     */
    static Map<String, JsonNode> reported(Domain domain, Instant now) {
        Map<String, JsonNode> reported = new LinkedHashMap<>();
        reported.put(COGNITO, JsonNodeFactory.instance.objectNode().put(ENABLED, false));
        reported.put(SNAPSHOTS, JsonNodeFactory.instance.objectNode().put(SNAPSHOT_HOUR, 0));
        domain.getSettings().forEach((name, value) -> reported.put(name, value.deepCopy()));
        if (reported.get(SNAPSHOT_PAUSE) instanceof ObjectNode pause) {
            pause.put("State", pauseState(pause, now));
        }
        if (reported.getOrDefault(AI_ML, JsonNodeFactory.instance.objectNode()).get(QUERY_GENERATION)
                instanceof ObjectNode queries && queries.has(DESIRED_STATE)) {
            queries.put("CurrentState", "ENABLED".equals(JsonNodes.asText(queries.get(DESIRED_STATE)))
                    ? "ENABLE_COMPLETE" : "DISABLE_COMPLETE");
        }
        return reported;
    }

    /** Whether the change is one that the guide lists as needing a blue/green deployment. */
    static boolean needsBlueGreen(Map<String, JsonNode> current, Map<String, JsonNode> merged) {
        JsonNode before = current.get(COGNITO);
        JsonNode after = merged.get(COGNITO);
        boolean cognito = enabled(before) != enabled(after) || enabled(after)
                && List.of(USER_POOL_ID, IDENTITY_POOL_ID).stream()
                        .anyMatch(member -> !after.path(member).equals(before.path(member)));
        return cognito || enabled(log(merged, AUDIT_LOGS)) && !enabled(log(current, AUDIT_LOGS));
    }

    private static JsonNode log(Map<String, JsonNode> settings, String type) {
        return settings.getOrDefault(LOG_PUBLISHING, JsonNodeFactory.instance.objectNode()).get(type);
    }

    private static String engineMode(Map<String, JsonNode> settings) {
        return settings.containsKey(ENGINE_MODE) ? JsonNodes.asText(settings.get(ENGINE_MODE)) : "GENERAL";
    }

    private static String pauseState(JsonNode pause, Instant now) {
        if (!enabled(pause)) {
            return "Disabled";
        }
        if (pause.has(START_TIME) && now.isBefore(instant(pause, START_TIME))) {
            return "Scheduled";
        }
        return pause.has(END_TIME) && !now.isBefore(instant(pause, END_TIME)) ? "Completed" : "Active";
    }

    private static Instant instant(JsonNode holder, String member) {
        return Instant.ofEpochSecond(JsonNodes.asLong(holder.get(member), 0L));
    }

    private static JsonNode with(JsonNode before, JsonNode given) {
        if (!(before instanceof ObjectNode) || !(given instanceof ObjectNode)) {
            return given;
        }
        ObjectNode merged = (ObjectNode) before.deepCopy();
        given.properties().forEach(member -> {
            JsonNode held = merged.get(member.getKey());
            merged.set(member.getKey(), held == null ? member.getValue() : with(held, member.getValue()));
        });
        return merged;
    }

    private static JsonNode logTypes(String member, JsonNode value) {
        ObjectNode types = JsonNodeFactory.instance.objectNode();
        requireStructure(member, value).properties().forEach(type -> {
            if (!LOG_TYPES.contains(type.getKey())) {
                throw invalid(member + " has the unknown log type " + type.getKey() + ".");
            }
            types.set(type.getKey(), LOG_OPTION.read(member + "." + type.getKey(), type.getValue()));
        });
        return types;
    }

    private static JsonNode snapshotPause(String member, JsonNode value) {
        JsonNode pause = structure(Map.of(ENABLED, OpenSearchSettings::flag, START_TIME, OpenSearchSettings::time,
                END_TIME, OpenSearchSettings::time), ENABLED).read(member, value);
        if (pause.has(START_TIME) && pause.has(END_TIME)
                && instant(pause, START_TIME).plus(LONGEST_PAUSE).isBefore(instant(pause, END_TIME))) {
            throw invalid("The maximum allowed duration between " + START_TIME + " and " + END_TIME + " is 3 days.");
        }
        return pause;
    }

    /** A structure of these members. Others are left out, as AWS ignores a member that its model does not have. */
    private static Shape structure(Map<String, Shape> members, String... required) {
        return (name, value) -> {
            requireStructure(name, value);
            ObjectNode read = JsonNodeFactory.instance.objectNode();
            members.forEach((member, shape) -> {
                if (value.hasNonNull(member)) {
                    read.set(member, shape.read(name + "." + member, value.get(member)));
                }
            });
            for (String member : required) {
                if (!read.has(member)) {
                    throw invalid(name + "." + member + " is required.");
                }
            }
            return read;
        };
    }

    private static JsonNode requireStructure(String member, JsonNode value) {
        if (!value.isObject()) {
            throw invalid(member + " must be a structure.");
        }
        return value;
    }

    private static JsonNode flag(String member, JsonNode value) {
        if (!value.isBoolean()) {
            throw invalid(member + " must be true or false.");
        }
        return value;
    }

    private static JsonNode hour(String member, JsonNode value) {
        if (!value.isIntegralNumber() || JsonNodes.asLong(value, -1L) < 0 || JsonNodes.asLong(value, -1L) > 23) {
            throw invalid(member + " must be an hour from 0 to 23.");
        }
        return value;
    }

    /** A time in seconds since the epoch, which a template gives in ISO 8601 form. */
    private static JsonNode time(String member, JsonNode value) {
        if (value.isNumber()) {
            return JsonNodeFactory.instance.numberNode(JsonNodes.asLong(value, 0L));
        }
        try {
            return JsonNodeFactory.instance.numberNode(Instant.parse(JsonNodes.asText(value, "")).getEpochSecond());
        } catch (DateTimeException e) {
            throw new AwsException("ValidationException", member + " must be a time: " + e.getMessage(), 400);
        }
    }

    private static Shape text(String pattern, int longest) {
        Pattern form = Pattern.compile(pattern);
        return (member, value) -> {
            if (!value.isString() || value.stringValue().length() > longest
                    || !form.matcher(value.stringValue()).matches()) {
                throw invalid(member + " must match " + pattern + " and have at most " + longest + " characters.");
            }
            return value;
        };
    }

    private static Shape oneOf(String... values) {
        return (member, value) -> {
            if (!value.isString() || !List.of(values).contains(value.stringValue())) {
                throw invalid(member + " must be one of " + String.join(", ", values) + ".");
            }
            return value;
        };
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
