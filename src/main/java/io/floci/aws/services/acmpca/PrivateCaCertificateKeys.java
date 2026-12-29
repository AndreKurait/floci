package io.floci.aws.services.acmpca;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import jakarta.enterprise.context.ApplicationScoped;
import org.bouncycastle.asn1.ASN1BitString;
import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.ASN1UniversalString;
import org.bouncycastle.asn1.x500.AttributeTypeAndValue;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.OtherName;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The condition keys of an {@code IssueCertificate} on the certificate it asks for ({@code acm-pca:x509*}), with the
 * values the AWS Private CA user guide gives them. They are read from what the certificate is made from, its request,
 * template and validity, by the code that makes it. "A key that doesn't apply to the certificate is absent". What the
 * service cannot read is refused, "instead of evaluating your policies without the key".
 */
@ApplicationScoped
public class PrivateCaCertificateKeys implements RequestConditionSpelling {

    private static final Logger LOG = Logger.getLogger(PrivateCaCertificateKeys.class);
    private static final String ISSUE = "acm-pca:IssueCertificate";
    private static final String PREFIX = "acm-pca:x509";
    private static final String CSR = "Csr";
    private static final Pattern URI_WITH_HOST = Pattern.compile("([^:/?#]+://)([^/?#]*)(.*)");

    /** "using the RFC 5280 names" */
    private static final Map<Integer, String> USAGES = usages();
    /** "Purposes defined in RFC 5280 also appear by name" */
    private static final Map<KeyPurposeId, String> PURPOSES = Map.of(KeyPurposeId.id_kp_serverAuth, "serverAuth",
            KeyPurposeId.id_kp_clientAuth, "clientAuth", KeyPurposeId.id_kp_codeSigning, "codeSigning",
            KeyPurposeId.id_kp_emailProtection, "emailProtection", KeyPurposeId.id_kp_timeStamping, "timeStamping",
            KeyPurposeId.id_kp_OCSPSigning, "OCSPSigning");

    private final Clock clock;

    public PrivateCaCertificateKeys() {
        this(Clock.systemUTC());
    }

    PrivateCaCertificateKeys(Clock clock) {
        this.clock = clock;
    }

    @Override
    public String namespace() {
        return "acm-pca";
    }

    @Override
    public String spell(String shape, String value) {
        return value;
    }

    /** With the template a request that names none takes. */
    @Override
    public Map<String, List<String>> made(String action, JsonNode body, String partition) {
        if (!ISSUE.equals(action)) {
            return Map.of();
        }
        Map<String, List<String>> keys = new LinkedHashMap<>();
        if (!body.hasNonNull("TemplateArn")) {
            keys.put("acm-pca:TemplateArn", List.of(PrivateCaTemplate.END_ENTITY.arn(partition)));
        }
        try {
            JsonNode request = withTextCsr(body);
            Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
            keys.putAll(of(PrivateCaCertificates.csr(PrivateCaRequests.csr(request)),
                    template(PrivateCaRequests.optionalText(request, "TemplateArn"), partition),
                    PrivateCaRequests.validity(request, now, true), PrivateCaRequests.validity(request, now, false)));
        } catch (AwsException refused) {
            // The service refuses the request for the same reason and makes no certificate that could hold a key.
            LOG.debugv("A certificate request gives no certificate keys: {0}", refused.getMessage());
        }
        return keys;
    }

    /**
     * The template {@code arn} names, whatever its partition: whether that is the request's own is the service's to
     * decide, which may place a Region no partition holds elsewhere than the check does.
     */
    private static PrivateCaTemplate template(String arn, String partition) {
        return PrivateCaTemplate.of(arn, AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).partition() : partition);
    }

    /** The keys of the certificate for {@code csr}; a {@code MalformedCSRException} for one with an unreadable name. */
    static Map<String, List<String>> of(PKCS10CertificationRequest csr, PrivateCaTemplate template, Instant notBefore,
                                        Instant notAfter) {
        try {
            Map<String, List<String>> keys = new LinkedHashMap<>();
            subject(keys, csr.getSubject());
            put(keys, "Key/algorithm", "RSA");
            put(keys, "Key/size", PrivateCaCertificates.rsaKey(csr).getModulus().bitLength());
            put(keys, "Signature/algorithm", "sha256WithRSAEncryption");
            put(keys, "Validity/notBefore", notBefore);
            put(keys, "Validity/notAfter", notAfter);
            Duration duration = Duration.between(notBefore, notAfter);
            put(keys, "Validity/durationDays", duration.toDays());
            put(keys, "Validity/durationHours", duration.toHours());
            Extensions extensions = PrivateCaCertificates.extensions(csr, template.root(), template.pathLength());
            if (extension(keys, "SAN", extensions.getExtension(Extension.subjectAlternativeName))) {
                names(keys, GeneralNames.fromExtensions(extensions, Extension.subjectAlternativeName));
            }
            if (extension(keys, "Ext/KeyUsage", extensions.getExtension(Extension.keyUsage))) {
                KeyUsage usage = KeyUsage.fromExtensions(extensions);
                keys.put(PREFIX + "Ext/KeyUsage", USAGES.entrySet().stream()
                        .filter(each -> usage.hasUsages(each.getKey())).map(Map.Entry::getValue).toList());
            }
            if (extension(keys, "Ext/ExtendedKeyUsage", extensions.getExtension(Extension.extendedKeyUsage))) {
                List<KeyPurposeId> purposes = Arrays.stream(ExtendedKeyUsage.fromExtensions(extensions).getUsages())
                        .distinct().toList();
                keys.put(PREFIX + "Ext/ExtendedKeyUsage", purposes.stream()
                        .flatMap(purpose -> Stream.concat(Stream.ofNullable(PURPOSES.get(purpose)),
                                Stream.of(purpose.getId()))).toList());
                put(keys, "Ext/ExtendedKeyUsage/count", purposes.size());
            }
            if (extension(keys, "Ext/BasicConstraints", extensions.getExtension(Extension.basicConstraints))) {
                BasicConstraints constraints = BasicConstraints.fromExtensions(extensions);
                put(keys, "Ext/BasicConstraints/CA", constraints.isCA());
                if (constraints.getPathLenConstraint() != null) {
                    put(keys, "Ext/BasicConstraints/pathLen", constraints.getPathLenConstraint());
                }
            }
            return keys;
        } catch (IOException | GeneralSecurityException | RuntimeException unreadable) {
            throw PrivateCaCertificates.malformedCsr(unreadable);
        }
    }

    /** Whether the certificate has {@code extension}, with the keys every extension has. */
    private static boolean extension(Map<String, List<String>> keys, String name, Extension extension) {
        put(keys, name + "/present", extension != null);
        if (extension != null) {
            put(keys, name + "/critical", extension.isCritical());
        }
        return extension != null;
    }

    private static void subject(Map<String, List<String>> keys, X500Name subject) {
        put(keys, "Subject/empty", Arrays.stream(subject.getRDNs()).allMatch(name -> name.size() == 0));
        Map.of("CN", BCStyle.CN, "C", BCStyle.C, "O", BCStyle.O, "OU", BCStyle.OU).forEach((name, type) -> {
            List<String> values = values(subject, type);
            if (!values.isEmpty()) {
                keys.put(PREFIX + "Subject/" + name, values);
            }
        });
    }

    /** "matched as written in the certificate" */
    private static List<String> values(X500Name name, ASN1ObjectIdentifier type) {
        return Arrays.stream(name.getRDNs()).map(RDN::getTypesAndValues).flatMap(Arrays::stream)
                .filter(attribute -> attribute.getType().equals(type)).map(AttributeTypeAndValue::getValue)
                .map(PrivateCaCertificateKeys::string).toList();
    }

    private static void names(Map<String, List<String>> keys, GeneralNames names) {
        put(keys, "SAN/count", names.getNames().length);
        for (GeneralName name : names.getNames()) {
            ASN1Encodable value = name.getName();
            switch (name.getTagNo()) {
                case GeneralName.dNSName -> add(keys, "SAN/DNS", host(ascii(value)));
                case GeneralName.iPAddress -> add(keys, "SAN/IP", address(value));
                case GeneralName.uniformResourceIdentifier -> add(keys, "SAN/URI", uri(ascii(value)));
                case GeneralName.rfc822Name -> add(keys, "SAN/RFC822", mailbox(ascii(value)));
                case GeneralName.directoryName -> directoryName(keys, X500Name.getInstance(value));
                case GeneralName.otherName -> otherName(keys, OtherName.getInstance(value));
                default -> {
                    // No key describes an X.400 address, an EDI party name or a registered ID beside the count.
                }
            }
        }
    }

    private static void directoryName(Map<String, List<String>> keys, X500Name name) {
        if (name.getRDNs().length == 0) {
            throw new IllegalArgumentException("An empty subject alternative name");
        }
        values(name, BCStyle.CN).forEach(value -> add(keys, "SAN/Name/CN", entry(value)));
    }

    /** No page says what the key holds of a value that is no text, so the key is there and its value not known. */
    private static void otherName(Map<String, List<String>> keys, OtherName name) {
        String key = "SAN/OtherName/" + name.getTypeID().getId();
        text(name.getValue()).ifPresentOrElse(value -> add(keys, key, entry(value)),
                () -> keys.computeIfAbsent(IamPolicyEvaluator.UNKNOWN_KEYS, ignored -> new ArrayList<>())
                        .add(PREFIX + key));
    }

    /** "Lowercased, with any trailing dot removed." */
    private static String host(String name) {
        String host = name.replaceFirst("\\.+$", "").toLowerCase(Locale.ROOT);
        return host.isEmpty() ? name : host;
    }

    /** "lowercases the domain part and removes any trailing dot. It doesn't change the local part" */
    private static String mailbox(String address) {
        int domain = address.lastIndexOf('@') + 1;
        return domain == 0 ? address : address.substring(0, domain) + host(address.substring(domain));
    }

    /** "The host is lowercased. The scheme, path, query, and fragment are unchanged." */
    private static String uri(String uri) {
        Matcher parts = URI_WITH_HOST.matcher(uri);
        if (!parts.matches()) {
            return uri;
        }
        int host = parts.group(2).lastIndexOf('@') + 1;
        return parts.group(1) + parts.group(2).substring(0, host)
                + parts.group(2).substring(host).toLowerCase(Locale.ROOT) + parts.group(3);
    }

    /** An IPv4-mapped IPv6 address as the IPv4 address it is, as "IPv4 ranges in your conditions also match them". */
    private static String address(ASN1Encodable value) {
        byte[] address = ASN1OctetString.getInstance(value).getOctets();
        try {
            String text = InetAddress.getByAddress(address).getHostAddress();
            return CidrCanonicalizer.canonicalIpv6Address(text).orElse(text);
        } catch (IOException unreadable) {
            throw new IllegalArgumentException("An IP address that is neither 4 nor 16 bytes long", unreadable);
        }
    }

    /**
     * A host, mail address or URI without the whitespace around it. The service "rejects a request whose CSR or custom
     * extension encodes one of these entries with Unicode characters".
     */
    private static String ascii(ASN1Encodable value) {
        String text = entry(string(value));
        if (text.chars().anyMatch(character -> character > 0x7f)) {
            throw new IllegalArgumentException("A subject alternative name that is not in ASCII");
        }
        return text.strip();
    }

    /** Refuses "A SAN entry that's empty, that contains only whitespace, or that contains a control character." */
    private static String entry(String text) {
        if (text.isBlank() || text.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("A blank subject alternative name, or one with a control character");
        }
        return text;
    }

    private static String string(ASN1Encodable value) {
        return text(value).orElseThrow(() -> new IllegalArgumentException("A name that is no text"));
    }

    /** The library gives a bit string and a string in UTF-32 as text too, in hexadecimal. */
    private static Optional<String> text(ASN1Encodable value) {
        return switch (value) {
            case ASN1UniversalString wide -> Optional.of(new String(wide.getOctets(), StandardCharsets.UTF_32BE));
            case ASN1BitString ignored -> Optional.empty();
            case ASN1String text -> Optional.of(text.getString());
            default -> Optional.empty();
        };
    }

    /** A CBOR request holds its CSR as bytes, which the service takes in the base64 text a JSON request has. */
    private static JsonNode withTextCsr(JsonNode body) {
        return body instanceof ObjectNode request && request.path(CSR).isBinary() ? request.deepCopy()
                .put(CSR, Base64.getEncoder().encodeToString(request.get(CSR).binaryValue())) : body;
    }

    private static void put(Map<String, List<String>> keys, String name, Object value) {
        keys.put(PREFIX + name, List.of(value.toString()));
    }

    private static void add(Map<String, List<String>> keys, String name, String value) {
        keys.computeIfAbsent(PREFIX + name, ignored -> new ArrayList<>()).add(value);
    }

    private static Map<Integer, String> usages() {
        Map<Integer, String> names = new LinkedHashMap<>();
        names.put(KeyUsage.digitalSignature, "digitalSignature");
        names.put(KeyUsage.nonRepudiation, "nonRepudiation");
        names.put(KeyUsage.keyEncipherment, "keyEncipherment");
        names.put(KeyUsage.dataEncipherment, "dataEncipherment");
        names.put(KeyUsage.keyAgreement, "keyAgreement");
        names.put(KeyUsage.keyCertSign, "keyCertSign");
        names.put(KeyUsage.cRLSign, "cRLSign");
        names.put(KeyUsage.encipherOnly, "encipherOnly");
        names.put(KeyUsage.decipherOnly, "decipherOnly");
        return names;
    }
}
