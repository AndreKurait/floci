package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.UiCustomization;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The branding of the classic hosted UI, of a user pool and of an app client that has its own. It is stored and
 * returned; Floci's sign-in page is not styled with it, and the logo's image is checked and not kept.
 */
@ApplicationScoped
public class CognitoUiCustomizationService {

    /** The app client id of the branding every client without its own has. */
    public static final String ALL_CLIENTS = "ALL";

    private static final int MAX_IMAGE_BYTES = 131072;
    private static final DateTimeFormatter CSS_VERSION =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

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

    private final CognitoService cognito;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Inject
    public CognitoUiCustomizationService(CognitoService cognito, ObjectMapper mapper, Clock clock) {
        this.cognito = cognito;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** SetUICustomization, which takes the branding away when it has neither a CSS nor an image. */
    public ObjectNode set(JsonNode request) {
        CognitoRequestShapes.check("SetUICustomization", request);
        String css = JsonNodes.asText(request.path("CSS"), null);
        if (css != null) {
            requireSupported(css);
        }
        boolean image = request.hasNonNull("ImageFile");
        if (image) {
            requireImage(request.get("ImageFile"));
        }
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), ALL_CLIENTS);
        UiCustomization before = find(poolId, clientId);
        if (!cognito.hasDomain(poolId)) {
            throw new AwsException("InvalidParameterException",
                    "There has to be an existing domain associated with this user pool", 400);
        }
        Instant now = clock.instant();
        UiCustomization customization = css == null && !image ? null : new UiCustomization(css,
                CSS_VERSION.format(now), before == null ? now.getEpochSecond() : before.creationDate(),
                now.getEpochSecond());
        put(poolId, clientId, customization);
        return response(poolId, clientId, customization);
    }

    /** GetUICustomization: the app client's branding, else the user pool's, else an empty object. */
    public ObjectNode get(JsonNode request) {
        CognitoRequestShapes.check("GetUICustomization", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), ALL_CLIENTS);
        UiCustomization own = find(poolId, clientId);
        return own != null ? response(poolId, clientId, own)
                : response(poolId, ALL_CLIENTS, find(poolId, ALL_CLIENTS));
    }

    /** What the app client was given itself or, with {@link #ALL_CLIENTS}, the user pool; null for nothing. */
    public UiCustomization find(String poolId, String clientId) {
        return ALL_CLIENTS.equals(clientId) ? cognito.describeUserPool(poolId).getUiCustomization()
                : cognito.describeUserPoolClient(poolId, clientId).getUiCustomization();
    }

    /** Gives the app client or the user pool {@code customization} as {@link #find} answered it, null for none. */
    public void put(String poolId, String clientId, UiCustomization customization) {
        if (ALL_CLIENTS.equals(clientId)) {
            cognito.changeUserPool(poolId, pool -> pool.setUiCustomization(customization));
        } else {
            cognito.changeUserPoolClient(poolId, clientId, client -> client.setUiCustomization(customization));
        }
    }

    private ObjectNode response(String poolId, String clientId, UiCustomization customization) {
        ObjectNode response = mapper.createObjectNode();
        ObjectNode branding = response.putObject("UICustomization");
        if (customization == null) {
            return response;
        }
        branding.put("UserPoolId", poolId).put("ClientId", clientId);
        if (customization.css() != null) {
            branding.put("CSS", customization.css());
        }
        branding.put("CSSVersion", customization.cssVersion())
                .put("LastModifiedDate", customization.lastModifiedDate())
                .put("CreationDate", customization.creationDate());
        return response;
    }

    private static void requireImage(JsonNode image) {
        if (!image.isString()) {
            throw new AwsException("SerializationException", "ImageFile must be a blob.", 400);
        }
        int length;
        try {
            length = Base64.getDecoder().decode(image.asString()).length;
        } catch (IllegalArgumentException e) {
            throw new AwsException("SerializationException", "ImageFile must be a Base64-encoded blob.", 400);
        }
        if (length > MAX_IMAGE_BYTES) {
            throw new AwsException("InvalidParameterException",
                    "ImageFile must have length less than or equal to " + MAX_IMAGE_BYTES, 400);
        }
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
}
