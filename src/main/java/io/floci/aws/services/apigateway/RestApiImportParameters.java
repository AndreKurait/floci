package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.servers.ServerVariable;
import io.swagger.v3.oas.models.servers.ServerVariables;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * What the {@code parameters} of ImportRestApi and PutRestApi say of a definition.
 *
 * @param basePath      what its base path is to its paths
 * @param documentation whether its documentation parts are imported
 * @param endpointType  the endpoint type of the API an import makes, or null
 */
public record RestApiImportParameters(BasePath basePath, boolean documentation, String endpointType) {

    public static final RestApiImportParameters NONE = new RestApiImportParameters(BasePath.IGNORE, true, null);

    /** The ways AWS names to read the base path of a definition. */
    public enum BasePath {
        IGNORE, PREPEND, SPLIT
    }

    /** The parameters {@code parameter} gives by their names; null for one that isn't there. */
    public static RestApiImportParameters of(UnaryOperator<String> parameter) {
        return new RestApiImportParameters(read(parameter.apply("basepath")),
                !"documentation".equals(parameter.apply("ignore")), parameter.apply("endpointConfigurationTypes"));
    }

    private static BasePath read(String value) {
        return value == null || value.isEmpty() ? BasePath.IGNORE : Arrays.stream(BasePath.values())
                .filter(basePath -> basePath.name().toLowerCase(Locale.ROOT).equals(value)).findFirst()
                .orElseThrow(() -> new AwsException("BadRequestException",
                        "Invalid basepath parameter '" + value + "'. Must be 'ignore'|'prepend'|'split'", 400));
    }

    /**
     * Puts the base path of {@code definition} before each of its paths, whole or without its first part, and makes a
     * path of it that has no methods.
     */
    void applyBasePath(OpenAPI definition) {
        List<String> parts = basePath == BasePath.IGNORE ? List.of() : parts(basePathOf(definition));
        List<String> before = basePath == BasePath.SPLIT && !parts.isEmpty() ? parts.subList(1, parts.size()) : parts;
        if (before.isEmpty()) {
            return;
        }
        String base = "/" + String.join("/", before);
        Paths paths = new Paths();
        paths.addPathItem(base, new PathItem());
        if (definition.getPaths() != null) {
            paths.setExtensions(definition.getPaths().getExtensions());
            definition.getPaths().forEach((path, item) ->
                    paths.addPathItem("/".equals(path) ? base : base + path, item));
        }
        definition.setPaths(paths);
    }

    /**
     * The value of the first {@code basePath} variable of the servers, else the first path a server's URL has. The
     * parser gives the {@code basePath} of Swagger 2.0 as such a URL.
     */
    private static String basePathOf(OpenAPI definition) {
        List<Server> servers = definition.getServers() == null ? List.of() : definition.getServers();
        return servers.stream().map(Server::getVariables).filter(Objects::nonNull)
                .map(variables -> variables.get("basePath")).filter(Objects::nonNull)
                .map(ServerVariable::getDefault).filter(Objects::nonNull).findFirst()
                .orElseGet(() -> servers.stream().map(RestApiImportParameters::path)
                        .filter(path -> !parts(path).isEmpty()).findFirst().orElse(""));
    }

    private static String path(Server server) {
        String path = server.getUrl() == null ? "" : server.getUrl().replaceFirst("^(?:[^/]*:)?//[^/]*", "");
        ServerVariables variables = server.getVariables() == null ? new ServerVariables() : server.getVariables();
        for (Map.Entry<String, ServerVariable> variable : variables.entrySet()) {
            path = path.replace("{" + variable.getKey() + "}",
                    Objects.requireNonNullElse(variable.getValue().getDefault(), ""));
        }
        return path;
    }

    private static List<String> parts(String path) {
        return Arrays.stream(path.split("/")).filter(part -> !part.isBlank()).toList();
    }
}
