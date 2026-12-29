package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.elbv2.model.Action;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * What Elastic Load Balancing asks of the actions of a listener or a rule, in AWS's words. A request is refused as a
 * whole. What a listener or rule holds already is not checked again: a rollback puts it back as it was.
 *
 * @see <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/application/rule-action-types.html">Action
 *     types for listener rules</a>
 * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/tree/f50b34c641b6/wire/elbv2">AWS's recorded
 *     answers</a>
 */
final class ElbV2ActionRules {

    private static final List<String> TYPES = List.of("forward", ElbV2AuthenticateActions.OIDC,
            ElbV2AuthenticateActions.COGNITO, "redirect", "fixed-response", "jwt-validation");
    /** The types of which a rule has one, its last action, in the order AWS names two of them in. */
    private static final List<String> ROUTING = List.of("fixed-response", "redirect", "forward");
    private static final Set<String> HTTPS_ONLY = Set.of(ElbV2AuthenticateActions.OIDC,
            ElbV2AuthenticateActions.COGNITO, "jwt-validation");

    private static final String REDIRECT_PROTOCOL = "^(HTTPS?|#\\{protocol\\})$";
    private static final List<String> REDIRECT_STATUS_CODES = List.of("HTTP_301", "HTTP_302");
    private static final List<String> PATH_PLACEHOLDERS = List.of("#{path}", "#{host}", "#{port}");
    private static final String FIXED_STATUS_CODE = "^(2|4|5)\\d\\d$";
    private static final List<String> CONTENT_TYPES = List.of("text/html", "application/json",
            "application/javascript", "text/css", "text/plain");
    /** By a listener's protocol, those of the target groups it forwards to. */
    private static final Map<String, Set<String>> FORWARDS = Map.of(
            "HTTP", Set.of("HTTP", "HTTPS"),
            "HTTPS", Set.of("HTTP", "HTTPS"),
            "TCP", Set.of("TCP", "TCP_UDP", "TCP_QUIC"),
            "TLS", Set.of("TCP", "TLS"),
            "UDP", Set.of("UDP", "TCP_UDP"),
            "TCP_UDP", Set.of("TCP_UDP"),
            "QUIC", Set.of("QUIC", "TCP_QUIC"),
            "TCP_QUIC", Set.of("TCP_QUIC"));
    private static final int MOST_TARGET_GROUPS = 5;
    private static final int HIGHEST_WEIGHT = 999;

    private ElbV2ActionRules() {
    }

    /** Refuses what the service model does not allow in {@code actions}, the request's member {@code list}. */
    static void requireModel(List<Action> actions, String list) {
        List<String> violations = violations(actions, list);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    /** What the service model does not allow in {@code actions}, for a request whose other members are checked too. */
    static List<String> violations(List<Action> actions, String list) {
        List<String> violations = new ArrayList<>();
        for (int i = 0; actions != null && i < actions.size(); i++) {
            addViolations(violations, actions.get(i), list + "." + (i + 1) + ".member.");
        }
        return violations;
    }

    private static void addViolations(List<String> violations, Action action, String path) {
        List<String> found = new ArrayList<>();
        found.add(notInEnum(path + "type", action.getType(), TYPES));
        if (action.getOrder() != null) {
            found.add(SmithyValidationErrors.outOfRange(path + "order", action.getOrder(), 1, 50000));
        }
        String redirect = path + "redirectConfig.";
        if (Stream.of(action.getRedirectProtocol(), action.getRedirectPort(), action.getRedirectHost(),
                action.getRedirectPath(), action.getRedirectQuery(), action.getRedirectStatusCode())
                .anyMatch(Objects::nonNull)) {
            found.add(mismatch(redirect + "protocol", action.getRedirectProtocol(), REDIRECT_PROTOCOL));
            found.add(lengthOutOfRange(redirect + "host", action.getRedirectHost(), 1, 128));
            found.add(lengthOutOfRange(redirect + "path", action.getRedirectPath(), 1, 128));
            found.add(lengthOutOfRange(redirect + "query", action.getRedirectQuery(), 0, 128));
            found.add(notInEnum(redirect + "statusCode", action.getRedirectStatusCode(), REDIRECT_STATUS_CODES));
        }
        String fixed = path + "fixedResponseConfig.";
        if (Stream.of(action.getFixedResponseMessageBody(), action.getFixedResponseStatusCode(),
                action.getFixedResponseContentType()).anyMatch(Objects::nonNull)) {
            found.add(lengthOutOfRange(fixed + "messageBody", action.getFixedResponseMessageBody(), 0, 1024));
            found.add(action.getFixedResponseStatusCode() == null ? SmithyValidationErrors.notNull(fixed + "statusCode")
                    : mismatch(fixed + "statusCode", action.getFixedResponseStatusCode(), FIXED_STATUS_CODE));
            found.add(lengthOutOfRange(fixed + "contentType", action.getFixedResponseContentType(), 0, 32));
        }
        found.stream().filter(Objects::nonNull).forEach(violations::add);
    }

    private static String notInEnum(String path, String value, List<String> allowed) {
        if (value == null) {
            return SmithyValidationErrors.notNull(path);
        }
        return allowed.contains(value) ? null : SmithyValidationErrors.notInEnum(value, path, allowed);
    }

    private static String mismatch(String path, String value, String pattern) {
        return value == null || value.matches(pattern) ? null : SmithyValidationErrors.pattern(path, value, pattern);
    }

    private static String lengthOutOfRange(String path, String value, int min, int max) {
        return value == null ? null : SmithyValidationErrors.lengthOutOfRange(path, value, min, max);
    }

    /** Refuses {@code actions}, null for none given, that a listener of {@code protocol} does not take. */
    static void require(List<Action> actions, String protocol) {
        if (actions == null) {
            return;
        }
        requireOneRoutingAction(actions);
        boolean https = "HTTPS".equalsIgnoreCase(protocol);
        boolean application = https || protocol == null || "HTTP".equalsIgnoreCase(protocol);
        for (Action action : actions) {
            if (!https && HTTPS_ONLY.contains(action.getType())) {
                throw invalidAction("Actions of type '" + action.getType() + "' are supported only on HTTPS listeners");
            }
            switch (action.getType()) {
                case "forward" -> requireForward(action, application);
                case "redirect" -> requireRedirect(action, https);
                case "fixed-response" -> {
                    String contentType = action.getFixedResponseContentType();
                    if (contentType != null && !CONTENT_TYPES.contains(contentType)) {
                        throw invalidAction("The ContentType must be one of:'" + String.join("', '", CONTENT_TYPES)
                                + "'.");
                    }
                }
                default -> { }
            }
        }
    }

    /**
     * Whether a listener forwards to target groups of this protocol, as the
     * <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/network/load-balancer-target-groups.html">Network
     * Load Balancers guide</a> tells. A gateway listener has no protocol, and a Lambda function's target group is held
     * as one of HTTP.
     */
    static boolean forwards(String listenerProtocol, String targetGroupProtocol) {
        if (listenerProtocol == null || targetGroupProtocol == null) {
            return true;
        }
        Set<String> protocols = FORWARDS.get(listenerProtocol.toUpperCase(Locale.ROOT));
        return protocols == null || protocols.contains(targetGroupProtocol.toUpperCase(Locale.ROOT));
    }

    private static void requireOneRoutingAction(List<Action> actions) {
        List<String> types = actions.stream().map(Action::getType).toList();
        for (String type : types) {
            if (types.indexOf(type) != types.lastIndexOf(type)) {
                throw invalidAction("You cannot specify multiple of the following action type: '" + type + "'");
            }
        }
        List<String> routing = ROUTING.stream().filter(types::contains).toList();
        if (routing.size() > 1) {
            throw invalidAction("Action types '" + String.join(",", routing) + "' cannot be specified together");
        }
        if (routing.isEmpty()) {
            return;
        }
        Action last = actions.get(types.indexOf(routing.getFirst()));
        for (Action action : actions) {
            if (action != last && action.getOrder() != null && last.getOrder() != null
                    && action.getOrder() >= last.getOrder()) {
                throw invalidAction("An action of type '" + last.getType()
                        + "' must have a higher order than all other actions");
            }
        }
    }

    private static void requireForward(Action action, boolean application) {
        if (action.getTargetGroups().size() > MOST_TARGET_GROUPS) {
            throw invalid("You cannot specify more than " + MOST_TARGET_GROUPS + " target groups per action");
        }
        for (Action.TargetGroupTuple group : action.getTargetGroups()) {
            // AWS's text leaves out 0, which it takes: a target group of that weight gets no requests.
            if (group.getWeight() != null && (group.getWeight() < 0 || group.getWeight() > HIGHEST_WEIGHT)) {
                throw invalid("The weight for the target group must be between 1 and " + HIGHEST_WEIGHT
                        + ", inclusive");
            }
        }
        if (application && Boolean.TRUE.equals(action.getStickinessEnabled())
                && action.getStickinessDurationSeconds() == null) {
            throw invalid("You must provide a duration when enabling target group stickiness");
        }
    }

    private static void requireRedirect(Action action, boolean https) {
        String port = action.getRedirectPort();
        if (port != null && !"#{port}".equals(port) && !isPort(port)) {
            throw invalidAction("The Port parameter must be either an integer between 1 and 65535 or '#{port}'.");
        }
        String path = action.getRedirectPath();
        if (path != null && !isPath(path)) {
            throw invalidAction("The Path parameter must be a valid path, should start with a '/', and may contain up"
                    + " to one of each of these placeholders: '" + String.join("', '", PATH_PLACEHOLDERS) + "'.");
        }
        if (https && "HTTP".equals(action.getRedirectProtocol())) {
            throw invalidAction("You cannot redirect HTTPS to HTTP.");
        }
        // Another query alone does not end the loop: "You must modify at least one of the following components to avoid
        // a redirect loop: protocol, hostname, port, or path."
        if (isKept(action.getRedirectProtocol(), "#{protocol}") && isKept(port, "#{port}")
                && isKept(action.getRedirectHost(), "#{host}") && isKept(path, "/#{path}")) {
            throw invalidAction("The redirect configuration is not valid because it creates a loop.");
        }
    }

    private static boolean isPort(String port) {
        return port.matches("[0-9]{1,5}") && Integer.parseInt(port) >= 1 && Integer.parseInt(port) <= 65535;
    }

    private static boolean isPath(String path) {
        String rest = path;
        for (String placeholder : PATH_PLACEHOLDERS) {
            rest = rest.replaceFirst(Pattern.quote(placeholder), "");
        }
        return path.startsWith("/") && !rest.contains("#{");
    }

    private static boolean isKept(String component, String placeholder) {
        return component == null || component.equals(placeholder);
    }

    private static AwsException invalidAction(String message) {
        return new AwsException("InvalidLoadBalancerAction", message, 400);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }
}
