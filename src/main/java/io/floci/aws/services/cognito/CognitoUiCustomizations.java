package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.UiCustomization;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Classic hosted UI branding: the CSS and logo of a user pool ({@code ClientId} {@code ALL}, or none) and of single
 * app clients. A client without branding of its own takes the user pool's.
 */
public final class CognitoUiCustomizations {

    /** The {@code ClientId} that names the user pool's own branding. */
    public static final String ALL_CLIENTS = "ALL";
    /** AWS's recorded limit: a logo of exactly 100 KiB is stored, and one byte more is refused. */
    private static final int MAX_IMAGE_BYTES = 100 * 1024;
    private static final DateTimeFormatter VERSION = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .withZone(ZoneOffset.UTC);

    /**
     * The developer guide's list, under "Specifying CSS customizations in classic branding": "You can use any of the
     * following CSS class names".
     */
    private static final Set<String> SELECTORS = Set.of(".background-customizable", ".banner-customizable",
            ".errorMessage-customizable", ".idpButton-customizable", ".idpButton-customizable:hover",
            ".idpDescription-customizable", ".inputField-customizable", ".inputField-customizable:focus",
            ".label-customizable", ".legalText-customizable", ".logo-customizable",
            ".passwordCheck-valid-customizable", ".passwordCheck-notValid-customizable", ".redirect-customizable",
            ".socialButton-customizable", ".submitButton-customizable", ".submitButton-customizable:hover",
            ".textDescription-customizable");
    /** The guide: "Property values can contain HTML, except for" these statements. */
    private static final Pattern STATEMENT =
            Pattern.compile("@(?:import|supports|page|media)\\b", Pattern.CASE_INSENSITIVE);

    private final CognitoService service;
    private final Clock clock;

    CognitoUiCustomizations(CognitoService service, Clock clock) {
        this.service = service;
        this.clock = clock;
    }

    /** A customization with the {@code ClientId} it was set for. */
    public record Applied(String clientId, UiCustomization customization) {
    }

    /** A stored logo: its bytes and the media type its first bytes show. */
    record Logo(byte[] bytes, String mediaType) {
    }

    /** Replaces the branding whole: AWS does not set the CSS and the logo apart from each other. */
    public Applied set(JsonNode request) {
        CognitoRequestShapes.check("SetUICustomization", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), ALL_CLIENTS);
        requireTarget(poolId, clientId);
        String css = emptyToNull(JsonNodes.asText(request.path("CSS"), null));
        if (css != null) {
            requireSupported(css);
        }
        String image = image(request.path("ImageFile"));
        if (ALL_CLIENTS.equals(clientId)) {
            return service.changeUserPool(poolId, pool -> {
                UiCustomization set = replacing(pool.getUiCustomization(), css, image);
                pool.setUiCustomization(set);
                return new Applied(ALL_CLIENTS, set);
            });
        }
        return service.changeUserPoolClient(poolId, clientId, client -> {
            UiCustomization set = replacing(client.getUiCustomization(), css, image);
            client.setUiCustomization(set);
            return new Applied(clientId, set);
        });
    }

    /** What the app client itself has or, for {@link #ALL_CLIENTS}, the user pool; empty when none was ever set. */
    public Optional<UiCustomization> find(String poolId, String clientId) {
        return Optional.ofNullable(ALL_CLIENTS.equals(clientId)
                ? service.describeUserPool(poolId).getUiCustomization()
                : service.describeUserPoolClient(poolId, clientId).getUiCustomization());
    }

    /** Gives the app client or the user pool {@code customization} as {@link #find} answered it, null for none. */
    public void put(String poolId, String clientId, UiCustomization customization) {
        if (ALL_CLIENTS.equals(clientId)) {
            service.changeUserPool(poolId, pool -> {
                pool.setUiCustomization(customization);
                return pool;
            });
        } else {
            service.changeUserPoolClient(poolId, clientId, client -> {
                client.setUiCustomization(customization);
                return client;
            });
        }
    }

    /** The branding in effect for the request's client or user pool, empty when none was ever set. */
    Optional<Applied> get(JsonNode request) {
        CognitoRequestShapes.check("GetUICustomization", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), ALL_CLIENTS);
        requireTarget(poolId, clientId);
        UserPool pool = service.describeUserPool(poolId);
        return ALL_CLIENTS.equals(clientId)
                ? Optional.ofNullable(pool.getUiCustomization()).map(own -> new Applied(ALL_CLIENTS, own))
                : inEffect(pool, service.describeUserPoolClient(poolId, clientId));
    }

    /** The client's own branding, or the user pool's when the client has none to apply. */
    static Optional<Applied> inEffect(UserPool pool, UserPoolClient client) {
        UiCustomization own = client.getUiCustomization();
        UiCustomization shared = pool.getUiCustomization();
        if (shared != null && shared.brands() && (own == null || !own.brands())) {
            return Optional.of(new Applied(ALL_CLIENTS, shared));
        }
        return Optional.ofNullable(own).map(customization -> new Applied(client.getClientId(), customization));
    }

    /** The logo at the {@code ImageUrl} of {@code version}, empty once another customization replaced it. */
    Optional<Logo> logo(String poolId, String clientId, String version) {
        UiCustomization stored = find(poolId, clientId).orElse(null);
        if (stored == null || stored.image() == null || !stored.cssVersion().equals(version)) {
            return Optional.empty();
        }
        byte[] bytes = Base64.getDecoder().decode(stored.image());
        return Optional.of(new Logo(bytes, mediaType(bytes)));
    }

    /** PNG or JPEG, the formats the developer guide takes; anything else is served as bytes no browser renders. */
    private static String mediaType(byte[] bytes) {
        if (startsWith(bytes, 0x89, 'P', 'N', 'G')) {
            return "image/png";
        }
        return startsWith(bytes, 0xFF, 0xD8, 0xFF) ? "image/jpeg" : "application/octet-stream";
    }

    private static boolean startsWith(byte[] bytes, int... signature) {
        if (bytes.length < signature.length) {
            return false;
        }
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[i] & 0xFF) != signature[i]) {
                return false;
            }
        }
        return true;
    }

    private void requireTarget(String poolId, String clientId) {
        service.describeUserPool(poolId);
        if (!ALL_CLIENTS.equals(clientId)) {
            service.describeUserPoolClient(poolId, clientId);
        }
        if (service.domainsOf(poolId).isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "There has to be an existing domain associated with this user pool", 400);
        }
    }

    private UiCustomization replacing(UiCustomization stored, String css, String image) {
        Instant now = clock.instant();
        long seconds = now.getEpochSecond();
        return new UiCustomization(css, image, version(stored, now),
                stored == null ? seconds : stored.creationDate(), seconds);
    }

    /**
     * The time of the change, as AWS's versions read, or the second after the stored version when that is not over
     * yet: the version is part of the logo's URL, and a replaced logo needs another one.
     */
    private static String version(UiCustomization stored, Instant now) {
        String version = VERSION.format(now);
        if (stored == null || stored.cssVersion().compareTo(version) < 0) {
            return version;
        }
        return VERSION.format(VERSION.parse(stored.cssVersion(), Instant::from).plusSeconds(1));
    }

    private static String image(JsonNode file) {
        String encoded = emptyToNull(JsonNodes.asText(file, null));
        if (encoded == null) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "ImageFile is not Base64-encoded data.", 400);
        }
        if (bytes.length > MAX_IMAGE_BYTES) {
            throw new AwsException("InvalidParameterException", "The image must be less than 100KB.", 400);
        }
        return encoded;
    }

    private static void requireSupported(String css) {
        String rules = withoutComments(css);
        if (STATEMENT.matcher(rules).find()) {
            throw invalidCss("it must not have @import, @supports, @page or @media statements");
        }
        int from = 0;
        for (int open = rules.indexOf('{'); open >= 0; open = rules.indexOf('{', from)) {
            for (String selector : rules.substring(from, open).split(",", -1)) {
                if (!SELECTORS.contains(selector.strip())) {
                    throw invalidCss("'" + selector.strip() + "' is not a class it can style");
                }
            }
            int close = rules.indexOf('}', open);
            if (close < 0) {
                throw invalidCss("a rule is not closed");
            }
            from = close + 1;
        }
        if (!rules.substring(from).isBlank()) {
            throw invalidCss("'" + rules.substring(from).strip() + "' is not a rule");
        }
    }

    private static String withoutComments(String css) {
        StringBuilder rules = new StringBuilder();
        int from = 0;
        for (int start = css.indexOf("/*"); start >= 0; start = css.indexOf("/*", from)) {
            rules.append(css, from, start);
            int end = css.indexOf("*/", start + 2);
            if (end < 0) {
                return rules.toString();
            }
            from = end + 2;
        }
        return rules.append(css, from, css.length()).toString();
    }

    private static AwsException invalidCss(String reason) {
        return new AwsException("InvalidParameterException", "Invalid CSS: " + reason + ".", 400);
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
