package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.UriPaths;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The path of a request to an API. All that depends on the path comes from here, so the page an HTTP integration is
 * asked for is the one the route was chosen for and its authorization was checked for.
 *
 * @param decoded  the path after the stage, as it chooses the route and is named to authorizers and policies
 * @param encoded  the same path in its {@code /execute-api/...} form or another one of Floci's own, still encoded, as
 *                 an integration and an event get it; null off a request
 * @param received the path the client sent, with its repeated slashes; null off a request
 */
record ExecuteApiPath(String decoded, String encoded, String received) {

    private static final Pattern PARAMETERS = Pattern.compile(";[^/]*");
    private static final Pattern REPEATED_SLASHES = Pattern.compile("/{2,}");

    /**
     * The path the three parts describe, or empty when it can name different pages: when the client's path has a dot
     * segment that servers read differently ({@link UriPaths#singleReading}), with or without the {@code ;} parameters
     * JAX-RS drops, or when {@code encoded} does not name the page {@code decoded} does.
     */
    static Optional<ExecuteApiPath> of(String decoded, String encoded, String received) {
        boolean one = !hasDotSegment(decoded)
                && (received == null || hasOneReading(received))
                && (encoded == null || namesSamePage(encoded, decoded));
        return one ? Optional.of(new ExecuteApiPath(decoded, encoded, received)) : Optional.empty();
    }

    private static boolean hasOneReading(String path) {
        if (!hasDotSegment(path) && UriPaths.singleReading(path)
                .filter(decoded -> !hasDotSegment(withoutParameters(decoded))).isPresent()) {
            return true;
        }
        Optional<String> reading = readingWithoutParameters(path);
        return reading.isPresent() && !hasDotSegment(reading.get())
                && reading.equals(readingWithoutParameters(withoutParameters(path)));
    }

    private static Optional<String> readingWithoutParameters(String path) {
        return UriPaths.singleReading(path).map(ExecuteApiPath::withoutParameters).map(ExecuteApiPath::slashesJoined);
    }

    private static boolean namesSamePage(String encoded, String decoded) {
        if (hasDotSegment(encoded)) {
            return false;
        }
        String stageless = ApiGatewayExecuteController.rawStagelessPath(decoded, UriPaths.normalized(encoded));
        return stageless != null
                && UriPaths.singleReading(stageless).map(ExecuteApiPath::withoutTrailingSlash)
                        .equals(Optional.of(withoutTrailingSlash(slashesJoined(decoded))));
    }

    private static boolean hasDotSegment(String path) {
        return !UriPaths.withoutDotSegments(path).equals(path);
    }

    private static String withoutParameters(String path) {
        return PARAMETERS.matcher(path).replaceAll("");
    }

    private static String slashesJoined(String path) {
        return REPEATED_SLASHES.matcher(path).replaceAll("/");
    }

    private static String withoutTrailingSlash(String path) {
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }
}
