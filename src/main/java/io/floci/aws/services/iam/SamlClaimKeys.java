package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.SamlSignatures;
import org.w3c.dom.Element;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static io.floci.aws.services.iam.SAMLAssertionVerifier.children;

/**
 * The condition keys a verified SAML assertion is read as by a role's trust policy, each by its name after the
 * {@code saml:} prefix: {@code values} holds the ones it gives, and {@code unknown} the ones no page says how to read
 * from it, which {@link IamPolicyEvaluator#UNKNOWN_KEYS} has a Deny apply on and an Allow not.
 *
 * <p>The generated table ({@link IamAuthorizedActions#samlClaims}) names the key of each attribute, as the IAM User
 * Guide's "Mapping SAML attributes to AWS trust policy context keys" gives it, by the attribute's {@code Name}.
 */
record SamlClaimKeys(Map<String, List<String>> values, List<String> unknown) {

    private static final String OID = "urn:oid:";
    private static final String SUBJECT_TYPE = "sub_type";

    /**
     * The keys of an assertion {@code issuer} made of {@code subject} for {@code recipient}, accepted from the SAML
     * provider {@code providerArn}, with the attributes of its statements.
     */
    static SamlClaimKeys of(String issuer, String subject, String format, String recipient, String providerArn,
                            List<Element> attributes) {
        // "The format is account-ID/provider-friendly-name, such as 123456789012/SAMLProviderName."
        AwsArnUtils.Arn provider = AwsArnUtils.parse(providerArn);
        String doc = provider.accountId() + "/" + provider.resourceAfterType();
        Map<String, List<String>> values = new LinkedHashMap<>();
        values.put("aud", List.of(recipient));
        values.put("doc", List.of(doc));
        values.put("iss", List.of(issuer));
        // "BASE64 ( SHA1 ( "https://example.com/saml" + "123456789012" + "/MySAMLIdP" ) )"
        values.put("namequalifier", List.of(Base64.getEncoder().encodeToString(
                Digests.sha1((issuer + doc).getBytes(StandardCharsets.UTF_8)))));
        values.put("sub", List.of(subject));
        values.put(SUBJECT_TYPE, List.of(subjectType(format)));

        IamAuthorizedActions.SamlClaims table = IamAuthorizedActions.samlClaims();
        Set<String> unknown = new LinkedHashSet<>(table.unmapped());
        table.claims().stream().filter(key -> !values.containsKey(key)).forEach(unknown::add);
        if (unformatted(format)) {
            unknown.add(SUBJECT_TYPE);
        }
        for (Element attribute : attributes) {
            List<String> given = attributeValues(attribute);
            if (given.isEmpty()) {
                // No AttributeValue, so no key of the request.
                continue;
            }
            String name = attribute.getAttribute("Name");
            String key = table.attributes().get(name);
            // "If you include more than one, only one claim will be mapped", and the guide does not say which. Nor does
            // it say what a key it lists as holding one value is with an attribute of several.
            if (key != null && (values.putIfAbsent(key, given) != null
                    || given.size() > 1 && table.single().contains(key))) {
                unknown.add(key);
            }
            alsoNamed(name, attribute.getAttribute("FriendlyName"), key, table).forEach(unknown::add);
        }
        return new SamlClaimKeys(values, List.copyOf(unknown));
    }

    /**
     * The keys an attribute may stand for beside {@code key}, the one the guide maps its name to: the guide lists
     * "commonly used SAML attributes", so an attribute spelled as a key, or named by an object identifier of one, with
     * {@code urn:oid:} before it or without, may be read as that key too. Some identifiers of the guide's are not the
     * ones the attributes are registered with, which the table takes from the RFCs.
     */
    private static Stream<String> alsoNamed(String name, String friendlyName, String key,
                                            IamAuthorizedActions.SamlClaims table) {
        Stream<String> spelled = table.attributes().values().stream()
                .filter(other -> other.equalsIgnoreCase(name) || other.equalsIgnoreCase(friendlyName));
        String identifier = name.regionMatches(true, 0, OID, 0, OID.length()) ? name.substring(OID.length()) : name;
        return Stream.concat(spelled, table.identifiers().getOrDefault(identifier, List.of()).stream())
                .filter(other -> !other.equals(key));
    }

    private static List<String> attributeValues(Element attribute) {
        List<String> values = new ArrayList<>();
        for (Element value : children(attribute, SAMLAssertionVerifier.SAML, "AttributeValue")) {
            values.add(value.getTextContent());
        }
        return values;
    }

    /**
     * "If the format includes the prefix urn:oasis:names:tc:SAML:2.0:nameid-format, that prefix is removed. ... If the
     * format includes any other prefix, the format is returned with no modifications." A name ID that gives none is
     * read as unspecified, a reading of Floci's: the SAML 2.0 specification calls the one in effect so, and no AWS page
     * says what the key holds then, which is why it is unknown as well.
     */
    private static String subjectType(String format) {
        String given = unformatted(format) ? SamlSignatures.UNSPECIFIED_NAME_ID : format;
        String prefix = IamAuthorizedActions.samlClaims().subjectTypePrefix() + ":";
        return given.startsWith(prefix) ? given.substring(prefix.length()) : given;
    }

    private static boolean unformatted(String format) {
        return format == null || format.isBlank();
    }

    /** The one value of a key that holds a part of the assertion every assertion has. */
    String value(String key) {
        return values.get(key).getFirst();
    }

    /** The keys a session opened with the assertion keeps for its requests, by their full names. */
    Map<String, String> ofSession() {
        Map<String, String> kept = new LinkedHashMap<>();
        for (String key : IamAuthorizedActions.samlClaims().session()) {
            if (values.containsKey(key)) {
                kept.put(SAMLTrustPolicyEvaluator.SAML_KEY_PREFIX + key, value(key));
            }
        }
        return kept;
    }

    /** The unknown keys by their full names. */
    List<String> unknownKeys() {
        return unknown.stream().map(key -> SAMLTrustPolicyEvaluator.SAML_KEY_PREFIX + key).toList();
    }
}
