package io.floci.aws.services.ecs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.services.ecs.model.Attribute;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The {@code ECS_} variables an EC2 instance's user data gives the ECS agent in {@link #FILE}. They are read from the
 * text, whether a script or a cloud config writes them there with {@code echo}, a here-document or a file of its own.
 * A value that only a shell can compute is left out.
 */
public record EcsAgentConfig(Map<String, String> variables) {

    /** Where the agent of the ECS-optimized AMI reads its configuration. */
    public static final String FILE = "/etc/ecs/ecs.config";

    private static final Pattern VARIABLE = Pattern.compile("(?:^|(?<=[\\s\"']))(ECS_[A-Z0-9_]+)=");
    private static final Pattern UNQUOTED = Pattern.compile("[^\\s\"';&|<>]*");
    private static final Pattern REDIRECTION = Pattern.compile("\\s*(?:>|\\|).*$");

    public EcsAgentConfig {
        variables = Collections.unmodifiableMap(new LinkedHashMap<>(variables));
    }

    /** What {@code userData} configures; no variables for an instance that is to run no ECS agent. */
    public static EcsAgentConfig of(String userData) {
        Map<String, String> variables = new LinkedHashMap<>();
        String text = userData == null || userData.isBlank() ? "" : UserDataPipeline.decodeUserDataPayload(userData);
        // echo -e "ECS_CLUSTER=a\nECS_LOGLEVEL=debug" writes a line for each.
        for (String line : text.split("\\R|\\\\n")) {
            if (line.strip().startsWith("#")) {
                continue;
            }
            Matcher variable = VARIABLE.matcher(line);
            while (variable.find()) {
                char before = variable.start() == 0 ? ' ' : line.charAt(variable.start() - 1);
                String value = value(before, line.substring(variable.end()));
                if (!value.isEmpty() && !value.contains("$") && !value.contains("`")) {
                    variables.put(variable.group(1), value);
                }
            }
        }
        return new EcsAgentConfig(variables);
    }

    /** The value in {@code rest}, which ends with the quote that {@code before} opened, if it is one. */
    private static String value(char before, String rest) {
        if (before == '"' || before == '\'') {
            return quoted(before, rest);
        }
        if (rest.startsWith("\"") || rest.startsWith("'")) {
            return quoted(rest.charAt(0), rest.substring(1));
        }
        if (rest.startsWith("{") || rest.startsWith("[")) {
            return REDIRECTION.matcher(rest).replaceFirst("").strip();
        }
        Matcher word = UNQUOTED.matcher(rest);
        return word.lookingAt() ? word.group() : "";
    }

    private static String quoted(char quote, String rest) {
        int end = rest.indexOf(quote);
        while (quote == '"' && end > 0 && rest.charAt(end - 1) == '\\') {
            end = rest.indexOf(quote, end + 1);
        }
        String value = (end < 0 ? rest : rest.substring(0, end)).strip();
        return quote == '"' ? value.replace("\\\"", "\"") : value;
    }

    /** The cluster the agent registers its instance with, by name or ARN; empty when the user data names none. */
    public Optional<String> cluster() {
        return Optional.ofNullable(variables.get("ECS_CLUSTER"));
    }

    /** The attributes {@code ECS_INSTANCE_ATTRIBUTES} gives the container instance. */
    public List<Attribute> attributes() {
        String json = variables.get("ECS_INSTANCE_ATTRIBUTES");
        if (json == null) {
            return List.of();
        }
        try {
            JsonNode attributes = JacksonConfig.jsonMapper().readTree(json);
            return attributes.properties().stream()
                    .map(entry -> new Attribute(entry.getKey(), entry.getValue().asString(), null, null)).toList();
        } catch (JacksonException notJson) {
            return List.of();
        }
    }

    /** The variables as {@link #FILE} holds them. */
    public String text() {
        return variables.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue() + "\n")
                .collect(Collectors.joining());
    }
}
