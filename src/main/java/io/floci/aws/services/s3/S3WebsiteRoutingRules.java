package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import io.floci.aws.services.s3.model.WebsiteRoutingRule.Condition;
import io.floci.aws.services.s3.model.WebsiteRoutingRule.Redirect;

import java.util.List;
import java.util.Set;

/** The {@code RoutingRules} of a website configuration: their XML, S3's refusals, and the rule a request meets. */
final class S3WebsiteRoutingRules {

    private static final int MAX_RULES = 50;
    private static final Set<String> CONDITION_MEMBERS = Set.of("KeyPrefixEquals", "HttpErrorCodeReturnedEquals");
    private static final Set<String> REDIRECT_MEMBERS =
            Set.of("Protocol", "HostName", "ReplaceKeyPrefixWith", "ReplaceKeyWith", "HttpRedirectCode");
    private static final Set<Integer> REDIRECT_CODES = Set.of(301, 302, 303, 304, 305, 307, 308);

    private S3WebsiteRoutingRules() {
    }

    /**
     * The rules in a {@code WebsiteConfiguration} document, null when it has none. Only the document's shape is
     * checked here, see {@link #validate} for the values.
     */
    static List<WebsiteRoutingRule> read(String xml) {
        XmlElement document = XmlParser.parseDocumentElementTree(xml);
        if (document == null) {
            throw S3Controller.malformedXml();
        }
        XmlElement rules = document.child("RoutingRules");
        if (rules == null) {
            return null;
        }
        if (document.count("RoutingRules") > 1 || rules.children().isEmpty()) {
            throw S3Controller.malformedXml();
        }
        return rules.children().stream().map(S3WebsiteRoutingRules::readRule).toList();
    }

    private static WebsiteRoutingRule readRule(XmlElement rule) {
        requireMembers(rule, Set.of("Condition", "Redirect"));
        XmlElement condition = rule.child("Condition");
        XmlElement redirect = rule.child("Redirect");
        if (!"RoutingRule".equals(rule.name()) || redirect == null) {
            throw S3Controller.malformedXml();
        }
        if (condition != null) {
            requireMembers(condition, CONDITION_MEMBERS);
        }
        requireMembers(redirect, REDIRECT_MEMBERS);
        return new WebsiteRoutingRule(
                condition == null ? null
                        : new Condition(text(condition, "KeyPrefixEquals"),
                                code(condition, "HttpErrorCodeReturnedEquals")),
                new Redirect(text(redirect, "Protocol"), text(redirect, "HostName"),
                        text(redirect, "ReplaceKeyPrefixWith"), text(redirect, "ReplaceKeyWith"),
                        code(redirect, "HttpRedirectCode")));
    }

    private static void requireMembers(XmlElement element, Set<String> members) {
        for (XmlElement child : element.children()) {
            if (!members.contains(child.name()) || element.count(child.name()) > 1) {
                throw S3Controller.malformedXml();
            }
        }
    }

    private static String text(XmlElement element, String member) {
        XmlElement child = element.child(member);
        return child == null ? null : child.rawText();
    }

    /** The number in a status code member. S3 reads an empty one as 0, which is then no valid code. */
    private static Integer code(XmlElement element, String member) {
        XmlElement child = element.child(member);
        if (child == null) {
            return null;
        }
        try {
            return child.text().isEmpty() ? 0 : Integer.valueOf(child.text());
        } catch (NumberFormatException expected) {
            throw S3Controller.malformedXml();
        }
    }

    /** Refuses the values S3 refuses, with its own words. A null list is a configuration without rules. */
    static void validate(List<WebsiteRoutingRule> rules) {
        if (rules == null) {
            return;
        }
        if (rules.size() > MAX_RULES) {
            throw invalid(rules.size() + " routing rules provided, the number of routing rules in a website "
                    + "configuration is limited to " + MAX_RULES + ".");
        }
        for (WebsiteRoutingRule rule : rules) {
            if (rule.condition() != null) {
                validate(rule.condition());
            }
            validate(rule.redirect());
        }
    }

    private static void validate(Condition condition) {
        Integer code = condition.httpErrorCodeReturnedEquals();
        if (code == null && condition.keyPrefixEquals() == null) {
            throw invalid("Condition cannot be empty. To redirect all requests without a condition, the condition "
                    + "element shouldn't be present.");
        }
        if (code != null && !(code >= 400 && code <= 417) && !(code >= 500 && code <= 505)) {
            throw invalid("The provided HTTP error code (" + code + ") is not valid. Valid codes are 4XX or 5XX.");
        }
    }

    private static void validate(Redirect redirect) {
        String protocol = redirect.protocol();
        if (protocol != null && !"http".equals(protocol) && !"https".equals(protocol)) {
            throw invalid("Invalid protocol, protocol can be http or https. If not defined the protocol will be "
                    + "selected automatically.");
        }
        String hostName = redirect.hostName();
        if (hostName != null && hostName.isBlank()) {
            throw invalid("The HostName cannot be blank. To redirect within the same domain, the element should not "
                    + "be present.");
        }
        if (hostName != null && hostName.chars().anyMatch(Character::isWhitespace)) {
            throw invalid("The HostName cannot contain spaces.");
        }
        Integer code = redirect.httpRedirectCode();
        if (code != null && !REDIRECT_CODES.contains(code)) {
            throw invalid("The provided HTTP redirect code (" + code + ") is not valid. Valid codes are 3XX except "
                    + "300.");
        }
        if (redirect.replaceKeyPrefixWith() != null && redirect.replaceKeyWith() != null) {
            throw invalid("You can only define ReplaceKeyPrefix or ReplaceKey but not both.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequest", message, 400);
    }

    /** Appends the {@code RoutingRules} element GetBucketWebsite answers. */
    static void append(XmlBuilder xml, List<WebsiteRoutingRule> rules) {
        xml.start("RoutingRules");
        for (WebsiteRoutingRule rule : rules) {
            xml.start("RoutingRule");
            Condition condition = rule.condition();
            if (condition != null) {
                xml.start("Condition")
                        .elem("KeyPrefixEquals", condition.keyPrefixEquals())
                        .elem("HttpErrorCodeReturnedEquals", text(condition.httpErrorCodeReturnedEquals()))
                        .end("Condition");
            }
            Redirect redirect = rule.redirect();
            xml.start("Redirect")
                    .elem("Protocol", redirect.protocol())
                    .elem("HostName", redirect.hostName())
                    .elem("ReplaceKeyPrefixWith", redirect.replaceKeyPrefixWith())
                    .elem("ReplaceKeyWith", redirect.replaceKeyWith())
                    .elem("HttpRedirectCode", text(redirect.httpRedirectCode()))
                    .end("Redirect")
                    .end("RoutingRule");
        }
        xml.end("RoutingRules");
    }

    private static String text(Integer code) {
        return code == null ? null : code.toString();
    }

    /**
     * The redirect of the first rule a request for {@code key} meets, null when it meets none. {@code error} is the
     * status the request failed with, and null before the object is looked up: a rule that names an error code only
     * applies to a failed request, any other one before that.
     */
    static S3Service.WebsiteResolution.RedirectByRule match(List<WebsiteRoutingRule> rules, String key,
                                                            Integer error) {
        if (rules == null) {
            return null;
        }
        for (WebsiteRoutingRule rule : rules) {
            Condition condition = rule.condition();
            Integer code = condition == null ? null : condition.httpErrorCodeReturnedEquals();
            String prefix = condition == null || condition.keyPrefixEquals() == null ? ""
                    : condition.keyPrefixEquals();
            if (key.startsWith(prefix) && (error == null ? code == null : error.equals(code))) {
                Redirect redirect = rule.redirect();
                return new S3Service.WebsiteResolution.RedirectByRule(redirect.protocol(), redirect.hostName(),
                        target(redirect, key, prefix),
                        redirect.httpRedirectCode() == null ? 301 : redirect.httpRedirectCode());
            }
        }
        return null;
    }

    /** The key of the {@code Location}, escaped for it. A replacement may hold a query or a fragment, so those stay. */
    private static String target(Redirect redirect, String key, String prefix) {
        if (redirect.replaceKeyWith() != null) {
            return S3Controller.escapeIllegalUriCharacters(redirect.replaceKeyWith());
        }
        if (redirect.replaceKeyPrefixWith() != null) {
            return S3Controller.escapeIllegalUriCharacters(redirect.replaceKeyPrefixWith())
                    + escape(key.substring(prefix.length()));
        }
        return escape(key);
    }

    private static String escape(String key) {
        return SigV4Canonicalization.uriEncode(key).replace("%2F", "/");
    }
}
