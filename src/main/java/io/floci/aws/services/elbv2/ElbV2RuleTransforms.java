package io.floci.aws.services.elbv2;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.UriPaths;
import io.floci.aws.services.elbv2.model.RuleTransform;
import io.floci.aws.services.elbv2.model.RuleTransform.Rewrite;
import io.vertx.core.http.HttpServerRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The transforms of one listener rule, which rewrite the Host header and the URL of the requests it forwards. They are
 * applied once the rule has matched, so they never change which rule a request takes.
 */
public final class ElbV2RuleTransforms {

    static final ElbV2RuleTransforms NONE = new ElbV2RuleTransforms(List.of(), List.of());

    // The codes of the access log's request_transform_status field.
    static final String SUCCESS = "TransformSuccess";
    static final String TOO_LONG = "TransformBufferTooSmall";
    static final String NOT_COMPILED = "TransformCompileError";
    static final String INVALID_HOST = "TransformInvalidHost";
    static final String INVALID_PATH = "TransformInvalidPath";
    static final String NOT_REPLACED = "TransformReplaceError";

    private static final int LONGEST_EXPRESSION = 1024;
    // The most the load balancer takes from a client, "16 K per request line, 16 K per single header".
    private static final int LONGEST_RESULT = 16 * 1024;
    private static final Pattern HOST =
            Pattern.compile("([A-Za-z0-9._-]{1,253}|\\[[0-9A-Fa-f:.]{2,45}\\])(:[0-9]{1,5})?");
    private static final Pattern PATH_AND_QUERY = Pattern.compile("/[^\\x00-\\x20\\x7F#]*");
    private static final Part UNMATCHED = new Part(null, null);

    private final List<CompiledRewrite> hostHeader;
    private final List<CompiledRewrite> url;

    private ElbV2RuleTransforms(List<CompiledRewrite> hostHeader, List<CompiledRewrite> url) {
        this.hostHeader = hostHeader;
        this.url = url;
    }

    /**
     * The transform a request describes, with null for each of the two configurations it does not have. Each is
     * specified "only when Type is" its own.
     */
    public static RuleTransform of(String type, List<Rewrite> hostHeader, List<Rewrite> url) {
        if (hostHeader != null && !RuleTransform.HOST_HEADER.equals(type)) {
            throw invalid("HostHeaderRewriteConfig can only be specified for a transform of type '"
                    + RuleTransform.HOST_HEADER + "'");
        }
        if (url != null && !RuleTransform.URL.equals(type)) {
            throw invalid("UrlRewriteConfig can only be specified for a transform of type '" + RuleTransform.URL + "'");
        }
        return new RuleTransform(type, hostHeader != null ? hostHeader : url);
    }

    /** Refuses transforms Elastic Load Balancing does not take; null for a request that names none. */
    static void require(List<RuleTransform> transforms) {
        if (transforms == null) {
            return;
        }
        List<String> types = new ArrayList<>();
        for (RuleTransform transform : transforms) {
            String type = transform.type();
            if (!RuleTransform.HOST_HEADER.equals(type) && !RuleTransform.URL.equals(type)) {
                throw invalid("Transform type '" + type + "' must be one of '" + RuleTransform.HOST_HEADER + ","
                        + RuleTransform.URL + "'");
            }
            if (types.contains(type)) {
                throw invalid("A rule can have only one transform of type '" + type + "'");
            }
            types.add(type);
            if (transform.rewrites().isEmpty()) {
                throw invalid("A transform of type '" + type + "' must have a rewrite");
            }
            transform.rewrites().forEach(ElbV2RuleTransforms::require);
        }
    }

    private static void require(Rewrite rewrite) {
        if (rewrite.regex() == null || rewrite.replace() == null) {
            throw invalid("A rewrite must have both 'Regex' and 'Replace'");
        }
        if (rewrite.regex().length() > LONGEST_EXPRESSION || rewrite.replace().length() > LONGEST_EXPRESSION) {
            throw invalid("'Regex' and 'Replace' of a rewrite cannot contain more than " + LONGEST_EXPRESSION
                    + " characters");
        }
        try {
            PathPatternRegexValues.pattern(rewrite.regex());
        } catch (PatternSyntaxException e) {
            throw invalid("One or more provided transform regex values are not valid");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    static ElbV2RuleTransforms compile(List<RuleTransform> transforms) {
        return transforms.isEmpty() ? NONE
                : new ElbV2RuleTransforms(compile(transforms, RuleTransform.HOST_HEADER),
                        compile(transforms, RuleTransform.URL));
    }

    private static List<CompiledRewrite> compile(List<RuleTransform> transforms, String type) {
        return transforms.stream().filter(transform -> type.equals(transform.type()))
                .flatMap(transform -> transform.rewrites().stream()).map(CompiledRewrite::of).toList();
    }

    /** The path and query string {@code request} asks for, or null for a target without one, such as {@code *}. */
    static String pathAndQuery(HttpServerRequest request) {
        if (request.uri().startsWith("/")) {
            return request.uri();
        }
        String path = request.path();
        if (path == null || !path.startsWith("/")) {
            return null;
        }
        return request.query() == null ? path : path + "?" + request.query();
    }

    /**
     * Rewrites a request that would be sent with the Host header {@code host} and the path and query string
     * {@code uri}, null when it has none. As a host-header condition does, a rewrite of the host sees its name alone:
     * the port stays, unless the replacement names one.
     */
    Outcome apply(String host, String uri) {
        Part newHost = rewriteHost(host);
        Part newUri = rewrite(url, uri, PATH_AND_QUERY, INVALID_PATH);
        String status = newHost.failed() || newUri.status() == null ? newHost.status() : newUri.status();
        return newHost.failed() || newUri.failed() ? new Outcome(null, null, status)
                : new Outcome(changed(host, newHost), changed(uri, newUri), status);
    }

    /**
     * Whether what the rewrites make of {@code uri} names one page, and the same one when the dot segments of
     * {@code uri} are removed first: a rewrite sees them as the client sent them, unlike the rule's conditions.
     */
    boolean nameOnePage(String uri) {
        if (url.isEmpty() || uri == null) {
            return true;
        }
        int query = uri.indexOf('?') < 0 ? uri.length() : uri.indexOf('?');
        Optional<String> page = rewrittenPage(uri);
        return page.isPresent() && page.equals(rewrittenPage(
                UriPaths.withoutDotSegments(uri.substring(0, query)) + uri.substring(query)));
    }

    private Optional<String> rewrittenPage(String uri) {
        Part rewritten = rewrite(url, uri, PATH_AND_QUERY, INVALID_PATH);
        String sent = rewritten.value() != null ? rewritten.value() : uri;
        return UriPaths.singleReading(sent.split("\\?", 2)[0]);
    }

    private Part rewriteHost(String host) {
        int port = host == null ? -1 : ElbV2HostHeader.portSeparator(host);
        if (port < 0) {
            return rewrite(hostHeader, host, HOST, INVALID_HOST);
        }
        Part name = rewrite(hostHeader, host.substring(0, port), HOST, INVALID_HOST);
        return name.value() == null || ElbV2HostHeader.portSeparator(name.value()) >= 0 ? name
                : new Part(name.value() + host.substring(port), name.status());
    }

    private static String changed(String original, Part rewritten) {
        return rewritten.value() == null || rewritten.value().equals(original) ? null : rewritten.value();
    }

    /** What the first of {@code rewrites} that matches makes of {@code input}. */
    private static Part rewrite(List<CompiledRewrite> rewrites, String input, Pattern valid, String invalid) {
        if (input == null || input.isEmpty()) {
            return UNMATCHED;
        }
        for (CompiledRewrite rewrite : rewrites) {
            if (rewrite.pattern() == null) {
                return new Part(null, NOT_COMPILED);
            }
            Matcher matcher = rewrite.pattern().matcher(input);
            if (matcher.find()) {
                return replaced(matcher, rewrite.replace(), valid, invalid);
            }
        }
        return UNMATCHED;
    }

    private static Part replaced(Matcher matcher, String replace, Pattern valid, String invalid) {
        String result;
        try {
            result = matcher.replaceFirst(replace);
        } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
            // The replacement names a capture group the expression does not have.
            return new Part(null, NOT_REPLACED);
        }
        if (result.length() > LONGEST_RESULT) {
            return new Part(null, TOO_LONG);
        }
        return valid.matcher(result).matches() ? new Part(result, SUCCESS) : new Part(null, invalid);
    }

    /**
     * What the transforms made of a request.
     *
     * @param host   the new Host header, or null when it stays
     * @param uri    the new path and query string, or null when they stay
     * @param status the access log's code, or null when no rewrite matched
     */
    record Outcome(String host, String uri, String status) {

        /** Whether a rewrite matched and could not be carried out, which the load balancer answers with a 500. */
        boolean failed() {
            return status != null && !SUCCESS.equals(status);
        }
    }

    private record Part(String value, String status) {

        boolean failed() {
            return status != null && !SUCCESS.equals(status);
        }
    }

    private record CompiledRewrite(Pattern pattern, String replace) {

        static CompiledRewrite of(Rewrite rewrite) {
            try {
                return new CompiledRewrite(PathPatternRegexValues.pattern(rewrite.regex()), rewrite.replace());
            } catch (PatternSyntaxException e) {
                return new CompiledRewrite(null, rewrite.replace());
            }
        }
    }
}
