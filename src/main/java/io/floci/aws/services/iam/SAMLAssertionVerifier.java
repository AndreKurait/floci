package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.SamlSignatures;
import io.floci.aws.services.iam.model.SAMLPrivateKey;
import io.floci.aws.services.iam.model.SAMLProvider;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.iam.SAMLXml.child;
import static io.floci.aws.services.iam.SAMLXml.children;

/** Verifies the specific SAML assertion contract consumed by STS. */
final class SAMLAssertionVerifier {
    static final String SAML = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final String DS = "http://www.w3.org/2000/09/xmldsig#";
    private static final Pattern TEMPLATE_PLACEHOLDER = Pattern.compile("\\{(region|id)}");
    /** The shape of IAM's {@code SAMLProviderUUID} ({@code privateKeyIdType} in the IAM model). */
    private static final String SAML_PROVIDER_ID = "[A-Z0-9]{22,64}";
    static final String ASSERTION_INVALID = "The SAML assertion is invalid.";
    static final String SIGNATURE_INVALID = "Response signature invalid";
    /** What AWS answers for an assertion that names another role than the one asked for, or another provider. */
    static final String ROLE_NOT_ASSERTED =
            "SAML Assertion doesn't contain the requested Role and Metadata in the attributes";
    private static final String NO_SIGNED_ASSERTION =
            "Response (with optional signature) must contain an assertion with a mandatory signature";
    /** How long after its issuance AWS takes an assertion, whatever its conditions allow. */
    private static final Duration REDEEMED_WITHIN = Duration.ofMinutes(5);
    private static final String IDENTITY_TOKEN_INVALID = "InvalidIdentityToken";
    private static final String TOKEN_EXPIRED = "ExpiredTokenException";
    /** What an assertion in the clear is refused with where the provider requires encryption, Floci's wording. */
    static final String NOT_ENCRYPTED = "The SAML provider requires an encrypted assertion.";
    private static final String ROLE_SESSION_NAME = "https://aws.amazon.com/SAML/Attributes/RoleSessionName";
    /**
     * What an attribute carrying a session tag is named, the tag's key following it: the attribute the generated
     * {@code iam-authorized-actions.json} gives AssumeRoleWithSAML's session tags, from the IAM user guide's "include
     * the Attribute element with the Name attribute set to https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}".
     * None where the file gives no such companion, and then no attribute is a session tag.
     */
    private static final String PRINCIPAL_TAG = IamAuthorizedActions.sessionTags("sts:AssumeRoleWithSAML")
            .map(IamAuthorizedActions.Companion::carrier).orElse(null);
    /** What a session tag attribute naming no key is refused with, this package's own wording. */
    static final String TAG_KEY_MISSING =
            "A PrincipalTag attribute must name the tag key after the colon.";
    /**
     * What an attribute naming the keys to set as transitive is named: "include another Attribute
     * element with the Name attribute set to
     * https://aws.amazon.com/SAML/Attributes/TransitiveTagKeys", which unlike a tag attribute "is
     * an optional multivalued attribute", so each of its values is one key.
     */
    private static final String TRANSITIVE_TAG_KEYS =
            "https://aws.amazon.com/SAML/Attributes/TransitiveTagKeys";
    /**
     * What the attribute saying how long the session lasts is named. Its value "is an integer representing the number
     * of seconds for the session", which "can range from 900 seconds (15 minutes) to 43200 seconds (12 hours)", and in
     * an AssumeRoleWithSAML call "it can be used to shorten the duration of the session" (IAM User Guide, "Configure
     * SAML assertions for the authentication response").
     */
    private static final String SESSION_DURATION = "https://aws.amazon.com/SAML/Attributes/SessionDuration";
    private static final Pattern WHOLE_SECONDS = Pattern.compile("[0-9]{3,5}");
    private static final int SHORTEST_SESSION = 900;
    private static final int LONGEST_SESSION = 43_200;
    // The pattern AWS names in its error for a RoleSessionName attribute outside it.
    static final String ROLE_SESSION_NAME_INVALID = "RoleSessionName in AuthnResponse must match [a-zA-Z_0-9+=,.@-]{2,64}";
    private static final Pattern ROLE_SESSION_NAME_PATTERN = Pattern.compile("[a-zA-Z_0-9+=,.@-]{2,64}");

    private SAMLAssertionVerifier() {}

    /**
     * {@code roleSessionName} is null when the assertion carries no RoleSessionName attribute,
     * {@code principalTags} is empty when it carries no session tags, and
     * {@code transitiveTagKeys} is empty when it asks for none to be transitive, which is AWS's
     * default for a session. {@code recipient} is the sign-in endpoint the bearer confirmation was
     * accepted for, the endpoint a trust policy tests as {@code saml:aud}. {@code attributes} holds
     * every attribute of the assertion's statement, by its name, with the values it carries in order,
     * for an attribute a caller names itself: the source identity the generated table says an
     * assertion carries. {@code signingKeyHash} is the SHA-384 hash of the public key the signature was
     * verified with, in lowercase hex, which a trust policy tests as {@code aws:OriginIdentity/Issuer}.
     * {@code keys} is the assertion as the {@code saml:} keys of the trust policy. {@code sessionEnd} is when the
     * identity provider ends the session, null where the assertion does not say.
     */
    record Verified(String issuer, String subject, SamlClaimKeys keys,
                    Instant sessionEnd, List<RolePair> roles, String roleSessionName,
                    Map<String, String> principalTags, List<String> transitiveTagKeys, String recipient,
                    Map<String, List<String>> attributes, String signingKeyHash) {}
    record RolePair(String roleArn, String principalArn) {}

    /**
     * The {@code ID} of the assertion {@code encoded} carries, as CloudTrail records it for an
     * assertion STS accepted from {@code provider}; null when the assertion cannot be read.
     */
    static String assertionId(String encoded, SAMLProvider provider) {
        try {
            Element assertion = assertion(encoded, provider);
            String id = assertion == null ? null : assertion.getAttribute("ID");
            return id == null || id.isBlank() ? null : id;
        } catch (Exception ignored) {
            // Only an assertion STS already accepted is read here; one that cannot be is left out.
            return null;
        }
    }

    /**
     * The assertion {@code encoded} is or has in its response. One the identity provider encrypted is read with the
     * provider's private keys, the newest first; a provider that requires encryption gives no other, even beside it.
     */
    private static Element assertion(String encoded, SAMLProvider provider) throws Exception {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw unreadable("response encoding", "Invalid base64 SAMLResponse");
        }
        Element root = SAMLXml.document(new String(decoded, StandardCharsets.UTF_8)).getDocumentElement();
        boolean response = "Response".equals(root.getLocalName());
        Element assertion = response ? child(root, SAML, "Assertion") : root;
        if (assertion != null && provider.requiresEncryption()) {
            throw new InvalidAssertionException("assertion not encrypted", NOT_ENCRYPTED);
        }
        Element encrypted = assertion == null ? child(root, SAML, "EncryptedAssertion") : null;
        if (encrypted == null) {
            return assertion;
        }
        List<PrivateKey> keys = new ArrayList<>();
        for (SAMLPrivateKey key : provider.getPrivateKeys().reversed()) {
            keys.add(Pem.readPrivateKey(key.getPrivateKey()));
        }
        return SAMLDecryption.open(encrypted, keys);
    }

    /** The assertion of a caller of STS, which has to give a role: {@link #read}. */
    static Verified verify(String encoded, SAMLProvider provider, Instant now) throws InvalidAssertionException {
        Verified verified = read(encoded, provider, now);
        if (verified.roles().isEmpty()) {
            throw new InvalidAssertionException("role pair missing", ROLE_NOT_ASSERTED);
        }
        return verified;
    }

    /** What the assertion says, once its provider's signature, its dates, audience and recipient are found valid. */
    static Verified read(String encoded, SAMLProvider provider, Instant now) throws InvalidAssertionException {
        try {
            Element assertion = assertion(encoded, provider);
            if (assertion == null || !"Assertion".equals(assertion.getLocalName())
                    || !SAML.equals(assertion.getNamespaceURI())) {
                throw unreadable("assertion root", NO_SIGNED_ASSERTION);
            }
            String assertionId = assertion.getAttribute("ID");
            if (assertionId == null || assertionId.isBlank()) {
                throw invalid("assertion ID");
            }
            assertion.setIdAttribute("ID", true);
            Element signature = child(assertion, DS, "Signature");
            if (signature == null) {
                throw unreadable("signature missing", NO_SIGNED_ASSERTION);
            }
            Element signedInfo = child(signature, DS, "SignedInfo");
            if (signedInfo == null) {
                throw invalid("signed info missing");
            }
            X509Certificate certificate = certificate(provider.getCertificate());
            boolean valid;
            try {
                valid = SamlSignatures.validates(assertion, signature, certificate.getPublicKey());
            } catch (SamlSignatures.Rejected e) {
                if (e.problem() == SamlSignatures.Problem.TRANSFORM) {
                    throw new InvalidAssertionException("reference transform " + e.getMessage(), SIGNATURE_INVALID);
                }
                throw invalid("signature reference");
            }
            if (!valid) {
                throw new InvalidAssertionException("signature validation", SIGNATURE_INVALID);
            }
            Instant issued = instant(assertion.getAttribute("IssueInstant"));
            if (issued != null && now.isAfter(issued.plus(REDEEMED_WITHIN))) {
                throw new InvalidAssertionException("issue instant", TOKEN_EXPIRED,
                        "Token must be redeemed within 5 minutes of issuance");
            }

            String issuer = childText(assertion, SAML, "Issuer");
            if (!provider.getEntityId().equals(issuer)) {
                throw invalid("issuer");
            }
            Element conditions = child(assertion, SAML, "Conditions");
            if (conditions == null) {
                throw invalid("conditions missing");
            }
            Instant notBefore = instant(conditions.getAttribute("NotBefore"));
            Instant notOnOrAfter = instant(conditions.getAttribute("NotOnOrAfter"));
            if (notBefore != null && now.isBefore(notBefore)) {
                throw invalid("not before");
            }
            if (notOnOrAfter == null) {
                throw invalid("assertion expiry missing");
            }
            if (!now.isBefore(notOnOrAfter)) {
                throw new InvalidAssertionException("assertion expiry", TOKEN_EXPIRED, "Response has expired");
            }
            if (!restrictedToAws(provider, conditions)) {
                throw invalid("audience");
            }

            Element subject = child(assertion, SAML, "Subject");
            String name = childText(subject, SAML, "NameID");
            if (name == null || name.isBlank()) {
                throw invalid("subject");
            }
            Element nameId = child(subject, SAML, "NameID");
            String format = nameId == null ? null : nameId.getAttribute("Format");
            List<Element> confirmations = subject == null ? List.of() : children(subject, SAML, "SubjectConfirmation");
            if (confirmations.isEmpty()) {
                throw invalid("subject confirmation missing");
            }
            String acceptedRecipient = null;
            for (Element confirmation : confirmations) {
                if (!"urn:oasis:names:tc:SAML:2.0:cm:bearer".equals(confirmation.getAttribute("Method"))) {
                    continue;
                }
                Element confirmationData = child(confirmation, SAML, "SubjectConfirmationData");
                if (confirmationData == null) {
                    continue;
                }
                String recipient = confirmationData.getAttribute("Recipient");
                Instant confirmationExpiry = instant(confirmationData.getAttribute("NotOnOrAfter"));
                if (acceptsRecipient(provider, recipient)
                        && confirmationExpiry != null && now.isBefore(confirmationExpiry)) {
                    acceptedRecipient = recipient;
                    break;
                }
            }
            if (acceptedRecipient == null) {
                throw invalid("valid bearer subject confirmation missing");
            }

            List<RolePair> roles = new ArrayList<>();
            List<Element> attributes = new ArrayList<>();
            for (Element statement : children(assertion, SAML, "AttributeStatement")) {
                attributes.addAll(children(statement, SAML, "Attribute"));
            }
            for (Element attribute : attributes) {
                if (!"https://aws.amazon.com/SAML/Attributes/Role".equals(attribute.getAttribute("Name"))) {
                    continue;
                }
                for (Element value : children(attribute, SAML, "AttributeValue")) {
                    String[] pair = value.getTextContent().trim().split(",", -1);
                    if (pair.length != 2) {
                        throw invalid("role pair format");
                    }
                    if (AwsArnUtils.isArnFor(pair[0], "iam") && pair[1].contains(":" + IamResourceType.SAML_PROVIDER.prefix())) {
                        roles.add(new RolePair(pair[0], pair[1]));
                    } else if (AwsArnUtils.isArnFor(pair[1], "iam") && pair[0].contains(":" + IamResourceType.SAML_PROVIDER.prefix())) {
                        roles.add(new RolePair(pair[1], pair[0]));
                    } else {
                        throw invalid("role pair ARN");
                    }
                }
            }
            String roleSessionName = roleSessionName(attributes);
            SamlClaimKeys keys = SamlClaimKeys.of(issuer, name, format, acceptedRecipient, provider.getArn(),
                    attributes);
            return new Verified(issuer, name, keys, sessionEnd(assertion, attributes, now), roles,
                    roleSessionName, principalTags(attributes), transitiveTagKeys(attributes), acceptedRecipient,
                    attributeValues(attributes), Digests.sha384Hex(certificate.getPublicKey().getEncoded()));
        } catch (InvalidAssertionException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidAssertionException(e);
        }
    }

    /**
     * When the identity provider ends the session: the earliest of the {@code SessionNotOnOrAfter} of the assertion's
     * authentication statements and of the end of its SessionDuration attribute; null where it has neither. The
     * {@code NotOnOrAfter} of the conditions says until when the assertion is taken, not how long the session lasts.
     */
    private static Instant sessionEnd(Element assertion, List<Element> attributes, Instant now)
            throws InvalidAssertionException {
        List<Instant> ends = new ArrayList<>();
        for (Element statement : children(assertion, SAML, "AuthnStatement")) {
            Instant end = instant(statement.getAttribute("SessionNotOnOrAfter"));
            if (end != null) {
                ends.add(end);
            }
        }
        for (Element attribute : attributes) {
            if (SESSION_DURATION.equals(attribute.getAttribute("Name"))) {
                ends.add(now.plusSeconds(sessionDuration(childText(attribute, SAML, "AttributeValue"))));
            }
        }
        Instant end = ends.stream().min(Comparator.naturalOrder()).orElse(null);
        if (end != null && !now.isBefore(end)) {
            throw new InvalidAssertionException("session end", TOKEN_EXPIRED, "Response has expired");
        }
        return end;
    }

    private static int sessionDuration(String value) throws InvalidAssertionException {
        int seconds = value != null && WHOLE_SECONDS.matcher(value).matches() ? Integer.parseInt(value) : 0;
        if (seconds < SHORTEST_SESSION || seconds > LONGEST_SESSION) {
            throw invalid("session duration");
        }
        return seconds;
    }

    /**
     * The value of the RoleSessionName attribute, whose name is case-sensitive and which "contains
     * one AttributeValue element", or null when the assertion has no such attribute.
     */
    private static String roleSessionName(List<Element> attributes) throws InvalidAssertionException {
        for (Element attribute : attributes) {
            if (!ROLE_SESSION_NAME.equals(attribute.getAttribute("Name"))) {
                continue;
            }
            Element value = child(attribute, SAML, "AttributeValue");
            String sessionName = value == null ? "" : value.getTextContent();
            if (!ROLE_SESSION_NAME_PATTERN.matcher(sessionName).matches()) {
                throw new InvalidAssertionException("role session name", ROLE_SESSION_NAME_INVALID);
            }
            return sessionName;
        }
        return null;
    }

    /**
     * The session tags the assertion passes: "to pass SAML attributes as session tags, include the
     * Attribute element with the Name attribute set to
     * https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}. Use the AttributeValue element
     * to specify the value of the tag. Include a separate Attribute element for each session tag."
     *
     * <p>An attribute carries exactly one value, since "you must pass a single value for each
     * session tag" and STS "does not support multi-valued session tags", and an attribute carrying
     * none or several is refused rather than read as the first of them or dropped: a tag a policy
     * would have been evaluated with cannot go missing quietly. An attribute whose name ends at
     * the colon names no key and is refused the same way. The value is taken as the assertion
     * signed it, spaces included, tag values being allowed them, where trimming it would hand a
     * policy a value the provider never asserted. Two attributes naming one key leave the later,
     * which is how a tag key already on an identity resolves, a second tag replacing the first
     * rather than being added beside it.
     */
    private static Map<String, String> principalTags(List<Element> attributes) throws InvalidAssertionException {
        Map<String, String> tags = new LinkedHashMap<>();
        for (Element attribute : attributes) {
            String name = attribute.getAttribute("Name");
            if (PRINCIPAL_TAG == null || name == null || !name.startsWith(PRINCIPAL_TAG)) {
                continue;
            }
            String key = name.substring(PRINCIPAL_TAG.length());
            if (key.isEmpty()) {
                throw new InvalidAssertionException("principal tag key", TAG_KEY_MISSING);
            }
            List<Element> values = children(attribute, SAML, "AttributeValue");
            if (values.size() != 1) {
                throw new InvalidAssertionException("principal tag values", singleValueRequired(key));
            }
            tags.put(key, values.get(0).getTextContent());
        }
        return tags;
    }

    /**
     * The keys the assertion asks to set as transitive, in the order its values read.
     *
     * <p>This attribute is the one AWS publishes as multivalued, each value naming one key, so
     * several values are read rather than refused as a session tag's would be, and an attribute
     * carrying none asks for nothing. The value is taken as the assertion signed it, as a tag key
     * attribute's is. Which of them select a tag is the session's business, not this one's: a key
     * naming no session tag carries no tag onward, and nothing published says AWS refuses it.
     */
    private static List<String> transitiveTagKeys(List<Element> attributes) {
        List<String> keys = new ArrayList<>();
        for (Element attribute : attributes) {
            if (!TRANSITIVE_TAG_KEYS.equals(attribute.getAttribute("Name"))) {
                continue;
            }
            for (Element value : children(attribute, SAML, "AttributeValue")) {
                keys.add(value.getTextContent());
            }
        }
        return keys;
    }

    /** Each attribute's values, by the attribute's name, in the order the assertion gives them. */
    private static Map<String, List<String>> attributeValues(List<Element> attributes) {
        Map<String, List<String>> values = new LinkedHashMap<>();
        for (Element attribute : attributes) {
            List<String> own = values.computeIfAbsent(attribute.getAttribute("Name"), ignored -> new ArrayList<>());
            for (Element value : children(attribute, SAML, "AttributeValue")) {
                own.add(value.getTextContent());
            }
        }
        return values;
    }

    /** What an attribute carrying no single value for its tag is refused with, Floci's wording. */
    static String singleValueRequired(String key) {
        return "Session tag " + key + " must carry exactly one AttributeValue:"
                + " a session tag takes a single value.";
    }

    static X509Certificate certificate(String encoded) throws Exception {
        byte[] der = Base64.getDecoder().decode(encoded.replaceAll("\\s+", ""));
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
    }

    private static String childText(Node parent, String namespace, String local) {
        Element e = child(parent, namespace, local);
        return e == null ? null : e.getTextContent().trim();
    }

    private static Instant instant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static InvalidAssertionException invalid(String reason) {
        return new InvalidAssertionException(reason);
    }

    /** The refusal of a response that can't be read as one with a signed assertion. */
    private static InvalidAssertionException unreadable(String reason, String sentence) {
        return new InvalidAssertionException(reason,
                readerRefusal(sentence, "AuthSamlInvalidSamlResponseException"));
    }

    /**
     * What AWS says where the service that reads assertions refuses one before it is verified: that service's
     * {@code sentence}, its {@code errorCode} and a request ID of its own.
     */
    static String readerRefusal(String sentence, String errorCode) {
        return sentence + " (Service: AWSOpenIdDiscoveryService; Status Code: 400; Error Code: " + errorCode
                + "; Request ID: " + UUID.randomUUID() + "; Proxy: null)";
    }

    static final class InvalidAssertionException extends Exception {
        private final String awsCode;
        private final String awsMessage;

        InvalidAssertionException(Throwable cause) {
            super(cause);
            this.awsCode = IDENTITY_TOKEN_INVALID;
            this.awsMessage = ASSERTION_INVALID;
        }

        InvalidAssertionException(String message) {
            this(message, ASSERTION_INVALID);
        }

        InvalidAssertionException(String reason, String awsMessage) {
            this(reason, IDENTITY_TOKEN_INVALID, awsMessage);
        }

        InvalidAssertionException(String reason, String awsCode, String awsMessage) {
            super(reason);
            this.awsCode = awsCode;
            this.awsMessage = awsMessage;
        }

        /** This refusal as STS answers it. */
        AwsException refusal() {
            return new AwsException(awsCode, awsMessage, 400);
        }
    }

    /**
     * Whether {@code conditions} restrict the assertion to AWS. SAML 2.0 core (2.5.1.4) reads the audiences of one
     * restriction as alternatives and evaluates each restriction "independently", so every one has to name AWS.
     */
    private static boolean restrictedToAws(SAMLProvider provider, Element conditions) {
        List<Element> restrictions = children(conditions, SAML, "AudienceRestriction");
        return !restrictions.isEmpty() && restrictions.stream().allMatch(restriction ->
                children(restriction, SAML, "Audience").stream()
                        .anyMatch(audience -> acceptsAudience(provider, audience.getTextContent().trim())));
    }

    /**
     * Whether {@code audience} is AWS in the provider's partition: the entity ID of the metadata AWS publishes there,
     * or the sign-in URL without a Region, which AWS's evaluation suite names as the audience. A Region's sign-in URL
     * is a recipient alone, as neither names it. Where a partition publishes no metadata (the ISO ones) the commercial
     * entity ID is kept, as {@link #acceptsRecipient} keeps the commercial URL.
     */
    // Package-private for unit testing.
    static boolean acceptsAudience(SAMLProvider provider, String audience) {
        String partition = AwsArnUtils.parse(provider.getArn()).partition();
        return AwsRegionFacts.samlEntityId(partition).or(() -> AwsRegionFacts.samlEntityId("aws"))
                .map(audience::equals).orElse(false)
                || AwsRegionFacts.samlSignOnUrl(partition).map(audience::equals).orElse(false);
    }

    /**
     * Whether {@code recipient} is a sign-in endpoint a bearer assertion may name, in the provider's
     * partition: the console sign-on URL where the partition has one, and the regional forms where its
     * IAM guide gives them. The commercial and EUSC guides address the assertion to a Region's sign-in
     * endpoint, {@code https://region-code.signin.amazonaws-eusc.eu/saml}, or with the provider's id in
     * the path, {@code https://region-code.signin.amazonaws-eusc.eu/saml/acs/SAMLSP4SHN3UIS2D558H46}; EUSC
     * has only these. Any published Region of the partition and an id of the {@code SAMLProviderUUID}
     * shape IAM's model gives ({@code [A-Z0-9]{22,64}}) is accepted there. Floci assigns a provider no such id,
     * so the id is not compared. Where neither is published ({@code aws-iso-e}, {@code aws-iso-f}) the
     * commercial URL is kept, as every partition used before the per-partition table, rather than
     * refusing every assertion.
     */
    // Package-private for unit testing.
    static boolean acceptsRecipient(SAMLProvider provider, String recipient) {
        if (recipient == null) {
            return false;
        }
        String partition = AwsArnUtils.parse(provider.getArn()).partition();
        Optional<String> signOnUrl = AwsRegionFacts.samlSignOnUrl(partition);
        List<String> regional = Stream.of(AwsRegionFacts.samlRegionalAcsUrl(partition),
                AwsRegionFacts.samlRegionalSignInUrl(partition)).flatMap(Optional::stream).toList();
        if (signOnUrl.isEmpty() && regional.isEmpty()) {
            return AwsRegionFacts.samlSignOnUrl("aws").orElseThrow().equals(recipient);
        }
        return signOnUrl.map(recipient::equals).orElse(false)
                || regional.stream().anyMatch(template -> regionalRecipient(template, partition).matcher(recipient).matches());
    }

    /** {@code template}'s {@code {region}} as any published Region of {@code partition} and {@code {id}} as a provider id. */
    private static Pattern regionalRecipient(String template, String partition) {
        List<String> regions = AwsPartitions.find(partition).map(AwsPartition::regionIds).orElse(List.of());
        String regionAlternatives = regions.stream().map(Pattern::quote).collect(Collectors.joining("|", "(?:", ")"));
        StringBuilder regex = new StringBuilder();
        Matcher placeholders = TEMPLATE_PLACEHOLDER.matcher(template);
        int literalStart = 0;
        while (placeholders.find()) {
            regex.append(Pattern.quote(template.substring(literalStart, placeholders.start())));
            regex.append("region".equals(placeholders.group(1)) ? regionAlternatives : SAML_PROVIDER_ID);
            literalStart = placeholders.end();
        }
        regex.append(Pattern.quote(template.substring(literalStart)));
        return Pattern.compile(regex.toString());
    }
}
