package io.floci.aws.services.acmpca;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERBMPString;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERIA5String;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.DERUniversalString;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.OtherName;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrivateCaCertificateKeysTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-03-02T19:56:38Z");
    private static final String ISSUE = "acm-pca:IssueCertificate";
    private static final String PRINCIPAL_NAME = "1.3.6.1.4.1.311.20.2.3";
    private static final X500Name NOBODY = new X500Name("");

    private static KeyPair key;

    @BeforeAll
    static void key() throws Exception {
        key = CertificateRequests.key();
    }

    /** "a request for a validity of 90 days produces durationDays of 90 and durationHours of 2161" */
    @Test
    void anEndEntitysCertificateGivesEachKeyItApplies() throws Exception {
        String csr = CertificateRequests.csr(key, new X500Name("C=DE,O=Example,O=Second,OU=Web,CN=WWW.Example.com"),
                new GeneralName(GeneralName.dNSName, "www.example.com"),
                new GeneralName(GeneralName.iPAddress, "10.0.0.7"),
                new GeneralName(GeneralName.directoryName, new X500Name("CN=Other,O=Example")));

        assertEquals(new TreeMap<>(Map.ofEntries(
                Map.entry("acm-pca:TemplateArn", List.of("arn:aws:acm-pca:::template/EndEntityCertificate/V1")),
                Map.entry("acm-pca:x509Subject/empty", List.of("false")),
                Map.entry("acm-pca:x509Subject/C", List.of("DE")),
                Map.entry("acm-pca:x509Subject/O", List.of("Example", "Second")),
                Map.entry("acm-pca:x509Subject/OU", List.of("Web")),
                Map.entry("acm-pca:x509Subject/CN", List.of("WWW.Example.com")),
                Map.entry("acm-pca:x509Key/algorithm", List.of("RSA")),
                Map.entry("acm-pca:x509Key/size", List.of("2048")),
                Map.entry("acm-pca:x509Signature/algorithm", List.of("sha256WithRSAEncryption")),
                Map.entry("acm-pca:x509Validity/notBefore", List.of("2026-03-02T18:56:38Z")),
                Map.entry("acm-pca:x509Validity/notAfter", List.of("2026-05-31T19:56:38Z")),
                Map.entry("acm-pca:x509Validity/durationDays", List.of("90")),
                Map.entry("acm-pca:x509Validity/durationHours", List.of("2161")),
                Map.entry("acm-pca:x509SAN/present", List.of("true")),
                Map.entry("acm-pca:x509SAN/critical", List.of("false")),
                Map.entry("acm-pca:x509SAN/count", List.of("3")),
                Map.entry("acm-pca:x509SAN/DNS", List.of("www.example.com")),
                Map.entry("acm-pca:x509SAN/IP", List.of("10.0.0.7")),
                Map.entry("acm-pca:x509SAN/Name/CN", List.of("Other")),
                Map.entry("acm-pca:x509Ext/KeyUsage/present", List.of("true")),
                Map.entry("acm-pca:x509Ext/KeyUsage/critical", List.of("true")),
                Map.entry("acm-pca:x509Ext/KeyUsage", List.of("digitalSignature", "keyEncipherment")),
                Map.entry("acm-pca:x509Ext/ExtendedKeyUsage/present", List.of("true")),
                Map.entry("acm-pca:x509Ext/ExtendedKeyUsage/critical", List.of("false")),
                Map.entry("acm-pca:x509Ext/ExtendedKeyUsage", List.of("serverAuth", "1.3.6.1.5.5.7.3.1", "clientAuth",
                        "1.3.6.1.5.5.7.3.2")),
                Map.entry("acm-pca:x509Ext/ExtendedKeyUsage/count", List.of("2")),
                Map.entry("acm-pca:x509Ext/BasicConstraints/present", List.of("true")),
                Map.entry("acm-pca:x509Ext/BasicConstraints/critical", List.of("false")),
                Map.entry("acm-pca:x509Ext/BasicConstraints/CA", List.of("false")))),
                new TreeMap<>(made(request(csr, null, 90))));
    }

    /** The service refuses a template of another partition than its own, which a check may not know. */
    @Test
    void aTemplateOfAnotherPartitionGivesTheKeysOfItsCertificate() throws Exception {
        Map<String, List<String>> keys = made(request(CertificateRequests.csr(key, new X500Name("O=Example")),
                "arn:aws-us-gov:acm-pca:::template/RootCACertificate/V1", 365));

        assertEquals(List.of("true"), keys.get("acm-pca:x509Ext/BasicConstraints/CA"));
        assertEquals(List.of("365"), keys.get("acm-pca:x509Validity/durationDays"));
    }

    @ParameterizedTest
    @CsvSource({"RootCACertificate/V1,", "SubordinateCACertificate_PathLen0/V1, 0",
            "SubordinateCACertificate_PathLen3/V1, 3"})
    void aCaCertificateGivesItsConstraintsAndNoExtendedUse(String template, String pathLength) throws Exception {
        String csr = CertificateRequests.csr(key, new X500Name("O=Example"));

        Map<String, List<String>> keys = made(request(csr, "arn:aws:acm-pca:::template/" + template, 365));

        assertNull(keys.get("acm-pca:TemplateArn"));
        assertEquals(List.of("true"), keys.get("acm-pca:x509Ext/BasicConstraints/CA"));
        assertEquals(List.of("true"), keys.get("acm-pca:x509Ext/BasicConstraints/critical"));
        assertEquals(pathLength == null ? null : List.of(pathLength),
                keys.get("acm-pca:x509Ext/BasicConstraints/pathLen"));
        assertEquals(List.of("digitalSignature", "keyCertSign", "cRLSign"), keys.get("acm-pca:x509Ext/KeyUsage"));
        assertEquals(List.of("false"), keys.get("acm-pca:x509Ext/ExtendedKeyUsage/present"));
        assertEquals(List.of("false"), keys.get("acm-pca:x509SAN/present"));
        for (String absent : List.of("x509Ext/ExtendedKeyUsage", "x509Ext/ExtendedKeyUsage/critical",
                "x509Ext/ExtendedKeyUsage/count", "x509SAN/critical", "x509SAN/count", "x509SAN/DNS",
                "x509Subject/CN", "x509Subject/C", "x509Subject/OU")) {
            assertNull(keys.get("acm-pca:" + absent), absent);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "2, WWW.Example.COM., DNS, www.example.com",
            "2, ' *.Example.com ', DNS, *.example.com",
            "2, xn--Bcher-kva.example, DNS, xn--bcher-kva.example",
            "1, Jane.Doe@Example.COM., RFC822, Jane.Doe@example.com",
            "6, ' spiffe://Example.ORG/Path/A?Q=B#F ', URI, spiffe://example.org/Path/A?Q=B#F",
            "6, HTTPS://User:Pass@Example.com:8443/, URI, HTTPS://User:Pass@example.com:8443/",
            "6, urn:Example:A, URI, urn:Example:A"
    })
    void aHostIsReadInLowercaseAndTheRestAsWritten(int type, String written, String member, String value)
            throws Exception {
        Map<String, List<String>> keys = made(request(CertificateRequests.csr(key, NOBODY,
                new GeneralName(type, new DERIA5String(written))), null, 1));

        assertEquals(List.of(value), keys.get("acm-pca:x509SAN/" + member));
        assertEquals(List.of("true"), keys.get("acm-pca:x509Subject/empty"));
        assertEquals(List.of("true"), keys.get("acm-pca:x509SAN/critical"));
    }

    @ParameterizedTest
    @CsvSource({"::ffff:192.0.2.1, 192.0.2.1", "192.0.2.1, 192.0.2.1", "2001:DB8:0:0:0:0:0:1, 2001:db8::1"})
    void anAddressIsReadAsIamComparesIt(String written, String value) throws Exception {
        byte[] address = InetAddress.ofLiteral(written).getAddress();
        if (written.startsWith("::ffff:")) {
            byte[] mapped = new byte[16];
            mapped[10] = (byte) 0xff;
            mapped[11] = (byte) 0xff;
            System.arraycopy(address, address.length - 4, mapped, 12, 4);
            address = mapped;
        }

        assertEquals(List.of(value), made(request(CertificateRequests.csr(key, NOBODY,
                new GeneralName(GeneralName.iPAddress, new DEROctetString(address))), null, 1))
                .get("acm-pca:x509SAN/IP"));
    }

    /** One whose value is no text is there, with a value no policy may take for another. */
    @Test
    void anotherNameIsReadByItsType() throws Exception {
        String type = "acm-pca:x509SAN/OtherName/" + PRINCIPAL_NAME;
        Map<String, List<String>> keys = made(request(CertificateRequests.csr(key, NOBODY,
                other(new DERUTF8String("jane@example.com")), other(new DERUTF8String("joe@example.com"))), null, 1));
        assertEquals(List.of("jane@example.com", "joe@example.com"), keys.get(type));
        assertEquals(List.of("2"), keys.get("acm-pca:x509SAN/count"));

        Map<String, List<String>> unread = made(request(CertificateRequests.csr(key, NOBODY,
                other(new DERBitString(new byte[]{1}))), null, 1));
        assertNull(unread.get(type));
        assertEquals(List.of(type), unread.get(IamPolicyEvaluator.UNKNOWN_KEYS));
    }

    @Test
    void aCommonNameIsReadInEveryEncodingOfText() throws Exception {
        for (ASN1Encodable name : List.of(new DERUTF8String("J\u00fcrgen"), new DERBMPString("J\u00fcrgen"),
                new DERUniversalString("J\u00fcrgen".getBytes(StandardCharsets.UTF_32BE)))) {
            X500Name subject = new X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, name).build();
            assertEquals(List.of("J\u00fcrgen"), made(request(CertificateRequests.csr(key, subject), null, 1))
                    .get("acm-pca:x509Subject/CN"), name.getClass().getSimpleName());
        }
    }

    /** "it rejects the request with a MalformedCSRException instead of evaluating your policies without the key" */
    @ParameterizedTest
    @MethodSource("unreadable")
    void aNameThatCannotBeReadIsRefused(GeneralName name) throws Exception {
        String csr = CertificateRequests.csr(key, new X500Name("CN=example"), name);

        AwsException refused = assertThrows(AwsException.class, () -> PrivateCaCertificateKeys.of(
                PrivateCaCertificates.csr(csr), PrivateCaTemplate.END_ENTITY, NOW, NOW.plusSeconds(60)));

        assertEquals("MalformedCSRException", refused.getErrorCode());
        assertEquals(Set.of("acm-pca:TemplateArn"), made(request(csr, null, 1)).keySet());
    }

    static Stream<GeneralName> unreadable() {
        return Stream.of(
                new GeneralName(GeneralName.dNSName, new DERIA5String("")),
                new GeneralName(GeneralName.dNSName, new DERIA5String("  ")),
                new GeneralName(GeneralName.dNSName, new DERIA5String("www.example.com\u0000.example.org")),
                new GeneralName(GeneralName.dNSName, new DERIA5String("b\u00fccher.example")),
                new GeneralName(GeneralName.uniformResourceIdentifier, new DERIA5String("spiffe://example\n.org/")),
                new GeneralName(GeneralName.rfc822Name, new DERIA5String("\t")),
                new GeneralName(GeneralName.iPAddress, new DEROctetString(new byte[8])),
                new GeneralName(GeneralName.directoryName, NOBODY),
                other(new DERUTF8String("")));
    }

    /** What the reference lists for the action, but for the curve of a key, which none the service certifies has. */
    @Test
    void theKeysAreThoseOfTheServiceAuthorizationReference() throws Exception {
        String csr = CertificateRequests.csr(key, new X500Name("C=DE,O=Example,OU=Web,CN=a"),
                new GeneralName(GeneralName.dNSName, "a.example"), new GeneralName(GeneralName.iPAddress, "10.0.0.7"),
                new GeneralName(GeneralName.uniformResourceIdentifier, "spiffe://a/b"),
                new GeneralName(GeneralName.rfc822Name, "a@example.com"),
                new GeneralName(GeneralName.directoryName, new X500Name("CN=b")), other(new DERUTF8String("c")));
        Set<String> given = new HashSet<>(made(request(csr, null, 1)).keySet());
        given.addAll(made(request(csr, "arn:aws:acm-pca:::template/SubordinateCACertificate_PathLen1/V1", 1)).keySet());

        assertEquals(IamConditionContextResolver.ownKeys(ISSUE).stream()
                .filter(name -> !name.equals("acm-pca:x509Key/curve") && !name.equals("acm-pca:x509Key/namedCurve"))
                .collect(Collectors.toSet()), given.stream()
                .map(name -> name.replace(PRINCIPAL_NAME, "*")).collect(Collectors.toSet()));
    }

    @Test
    void theCertificateIsSignedWithWhatTheKeysSay() throws Exception {
        String csr = CertificateRequests.csr(key, NOBODY, new GeneralName(GeneralName.dNSName, "Www.Example.com"));
        String ca = PrivateCaCertificates.pem(key.getPrivate());
        Instant start = NOW.minusSeconds(3600);
        Instant end = NOW.plusSeconds(86_400);
        X509Certificate root = PrivateCaCertificates.issue(PrivateCaCertificates.csr(
                CertificateRequests.csr(key, new X500Name("CN=Root"))), ca, null, null, start, end);
        for (PrivateCaTemplate template : List.of(PrivateCaTemplate.END_ENTITY,
                PrivateCaTemplate.of("arn:aws:acm-pca:::template/SubordinateCACertificate_PathLen2/V1", "aws"))) {
            X509Certificate certificate = PrivateCaCertificates.issue(PrivateCaCertificates.csr(csr), ca, root,
                    template.pathLength(), start, end);
            Map<String, List<String>> keys =
                    PrivateCaCertificateKeys.of(PrivateCaCertificates.csr(csr), template, start, end);

            assertEquals(Date.from(Instant.parse(keys.get("acm-pca:x509Validity/notBefore").getFirst())),
                    certificate.getNotBefore());
            assertEquals(Date.from(Instant.parse(keys.get("acm-pca:x509Validity/notAfter").getFirst())),
                    certificate.getNotAfter());
            assertEquals(template.pathLength() == null ? -1 : template.pathLength(), certificate.getBasicConstraints());
            assertEquals(List.of(String.valueOf(template.pathLength() != null)),
                    keys.get("acm-pca:x509Ext/BasicConstraints/CA"));
            assertEquals(keys.get("acm-pca:x509Ext/KeyUsage").contains("keyCertSign"), certificate.getKeyUsage()[5]);
            assertEquals(keys.get("acm-pca:x509Ext/ExtendedKeyUsage/present"),
                    List.of(String.valueOf(certificate.getExtendedKeyUsage() != null)));
            // "The issued certificate contains the values as they were requested."
            assertEquals("Www.Example.com", certificate.getSubjectAlternativeNames().iterator().next().get(1));
            assertEquals(List.of("www.example.com"), keys.get("acm-pca:x509SAN/DNS"));
            assertTrue(certificate.getSigAlgName().equalsIgnoreCase("SHA256withRSA"));
        }
    }

    @Test
    void aCborRequestIsReadAsAJsonOneIs() throws Exception {
        String csr = CertificateRequests.csr(key, new X500Name("CN=a"));
        ObjectNode bytes = request(csr, null, 7);
        bytes.put("Csr", csr.getBytes(StandardCharsets.US_ASCII));

        assertEquals(made(request(csr, null, 7)), made(bytes));
        assertEquals(List.of("a"), made(bytes).get("acm-pca:x509Subject/CN"));
    }

    @Test
    void anotherActionHasNoCertificate() throws Exception {
        assertEquals(Map.of(), new PrivateCaCertificateKeys().made("acm-pca:GetCertificate",
                request(CertificateRequests.csr(key, new X500Name("CN=a")), null, 7), "aws"));
    }

    private static Map<String, List<String>> made(ObjectNode request) {
        return new PrivateCaCertificateKeys(Clock.fixed(NOW, ZoneOffset.UTC)).made(ISSUE, request, "aws");
    }

    private static ObjectNode request(String csr, String template, int days) {
        ObjectNode request = MAPPER.createObjectNode()
                .put("Csr", Base64.getEncoder().encodeToString(csr.getBytes(StandardCharsets.US_ASCII)))
                .put("TemplateArn", template);
        request.putObject("Validity").put("Type", "DAYS").put("Value", days);
        return request;
    }

    private static GeneralName other(ASN1Encodable value) {
        return new GeneralName(GeneralName.otherName, new OtherName(new ASN1ObjectIdentifier(PRINCIPAL_NAME), value));
    }
}
