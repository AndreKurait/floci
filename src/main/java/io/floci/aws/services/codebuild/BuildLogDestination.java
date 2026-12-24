package io.floci.aws.services.codebuild;

import io.floci.aws.services.codebuild.model.Build;

import java.util.HashMap;
import java.util.Map;

/** The CloudWatch Logs group and stream a build's log goes to. */
record BuildLogDestination(String group, String stream) {

    private static final String CLOUD_WATCH_LOGS = "cloudWatchLogs";
    private static final String STATUS = "status";

    /**
     * What a build's {@code logs} say before it has a log: the {@code cloudWatchLogs} settings it runs with, those of
     * {@code logsConfig}. "CloudWatch Logs are enabled by default."
     * (https://docs.aws.amazon.com/codebuild/latest/APIReference/API_LogsConfig.html)
     */
    static Map<String, Object> settings(Map<String, Object> logsConfig) {
        Map<String, Object> settings = new HashMap<>();
        settings.put(STATUS, "ENABLED");
        if (logsConfig != null && logsConfig.get(CLOUD_WATCH_LOGS) instanceof Map<?, ?> given) {
            given.forEach((name, value) -> settings.put(String.valueOf(name), value));
        }
        return Map.of(CLOUD_WATCH_LOGS, settings);
    }

    /**
     * Where {@code build}'s settings send its log: {@code stream} in the project's own group unless they name another
     * group, and under the prefix their {@code streamName} is, if any. Null when they turn CloudWatch Logs off.
     */
    static BuildLogDestination of(Build build, String projectName, String stream) {
        Map<?, ?> settings = build.getLogs() != null && build.getLogs().get(CLOUD_WATCH_LOGS) instanceof Map<?, ?> given
                ? given : Map.of();
        if ("DISABLED".equals(settings.get(STATUS))) {
            return null;
        }
        String group = text(settings.get("groupName"));
        String prefix = text(settings.get("streamName"));
        return new BuildLogDestination(group == null ? "/aws/codebuild/" + projectName : group,
                prefix == null ? stream : prefix + "/" + stream);
    }

    private static String text(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }
}
