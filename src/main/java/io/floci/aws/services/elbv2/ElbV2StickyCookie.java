package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;

import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Duration-based ALB cookies, scoped to one load balancer and target group.
 * See https://docs.aws.amazon.com/elasticloadbalancing/latest/application/edit-target-group-attributes.html#sticky-sessions.
 */
final class ElbV2StickyCookie {

    private static final long COOKIE_LIFETIME_SECONDS = 604800;
    private final ElbV2ClientSeal seal = new ElbV2ClientSeal();
    private final Clock clock;

    ElbV2StickyCookie() {
        this(Clock.systemUTC());
    }

    ElbV2StickyCookie(Clock clock) {
        this.clock = clock;
    }

    static long durationSeconds(TargetGroup group) {
        Map<String, String> attributes = group.getAttributes();
        // ALB-level cross-zone balancing is always on; only the target group can disable it.
        if (!Boolean.parseBoolean(attributes.get("stickiness.enabled"))
                || !"lb_cookie".equals(attributes.getOrDefault("stickiness.type", "lb_cookie"))
                || !("HTTP".equals(group.getProtocol()) || "HTTPS".equals(group.getProtocol()))
                || !("instance".equals(group.getTargetType()) || "ip".equals(group.getTargetType()))
                || "false".equals(attributes.get("load_balancing.cross_zone.enabled"))
                || "weighted_random".equals(attributes.get("load_balancing.algorithm.type"))) {
            return 0;
        }
        try {
            long duration = Long.parseLong(attributes.getOrDefault("stickiness.lb_cookie.duration_seconds", "86400"));
            return duration >= 1 && duration <= COOKIE_LIFETIME_SECONDS ? duration : 0;
        } catch (NumberFormatException ignored) {
            // Invalid stored attributes must not break data-plane requests.
            return 0;
        }
    }

    TargetDescription target(List<String> headers, String scope, TargetGroup group,
                             List<TargetDescription> candidates, long duration) {
        if (duration == 0) {
            return null;
        }
        String value = cookie(headers, "AWSALBCORS");
        if (value == null) {
            value = cookie(headers, "AWSALB");
        }
        if (value == null || value.length() > 2048) {
            return null;
        }
        String opened = seal.open(scope, value);
        if (opened == null) {
            // A stale, malformed or modified client cookie selects a new target instead.
            return null;
        }
        try {
            String[] binding = opened.split("\n", 3);
            if (binding.length != 3) {
                return null;
            }
            long age = clock.instant().getEpochSecond() - Long.parseLong(binding[0]);
            int port = Integer.parseInt(binding[1]);
            if (age < 0 || age >= duration || age >= COOKIE_LIFETIME_SECONDS) {
                return null;
            }
            return candidates.stream().filter(target -> binding[2].equals(target.getId())
                    && port == ElbV2HealthChecker.effectivePort(target, group)).findFirst().orElse(null);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    List<String> headers(String scope, TargetGroup group, TargetDescription target) {
        String value = seal.seal(scope, clock.instant().getEpochSecond() + "\n"
                + ElbV2HealthChecker.effectivePort(target, group) + "\n" + target.getId());
        String attributes = "; Expires=" + DateTimeFormatter.RFC_1123_DATE_TIME.format(
                clock.instant().plusSeconds(COOKIE_LIFETIME_SECONDS).atZone(ZoneOffset.UTC)) + "; Path=/";
        return List.of("AWSALB=" + value + attributes,
                "AWSALBCORS=" + value + attributes + "; SameSite=None; Secure");
    }

    private static String cookie(List<String> headers, String name) {
        for (String header : headers) {
            for (String part : header.split(";")) {
                String trimmed = part.trim();
                if (trimmed.startsWith(name + "=")) {
                    return trimmed.substring(name.length() + 1);
                }
            }
        }
        return null;
    }
}
