package io.floci.aws.services.acmpca;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.CertificateAuthority;
import software.amazon.awssdk.services.acmpca.model.CreateCertificateAuthorityRequest;
import software.amazon.awssdk.services.acmpca.model.GetCertificateResponse;
import software.amazon.awssdk.services.acmpca.model.IssueCertificateRequest;

import java.io.StringReader;
import java.io.StringWriter;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@Timeout(120)
class AcmPcaIntegrationTest {

    /** The common name of the authorities' subject. */
    private static final String NAME = "authority.internal";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount otherAccount = new TestAccount();

    private AcmPcaClient pca = account.client(AcmPcaClient.builder());

    @Test
    void supplementaryTagCharactersRoundTripAtTheLimits() {
        String ca = create(UUID.randomUUID().toString());
        String key = "𐐀".repeat(128);
        String value = "𐐀".repeat(256);
        pca.tagCertificateAuthority(input -> input.certificateAuthorityArn(ca)
                .tags(tag -> tag.key(key).value(value)));
        assertTrue(pca.listTags(input -> input.certificateAuthorityArn(ca)).tags().stream()
                .anyMatch(tag -> key.equals(tag.key()) && value.equals(tag.value())));
        error("InvalidTagException", () -> pca.tagCertificateAuthority(input -> input
                .certificateAuthorityArn(ca).tags(tag -> tag.key(key + "𐐀").value(value))));
        error("InvalidTagException", () -> pca.tagCertificateAuthority(input -> input
                .certificateAuthorityArn(ca).tags(tag -> tag.key(key).value(value + "𐐀"))));
        assertTrue(pca.listTags(input -> input.certificateAuthorityArn(ca)).tags().stream()
                .anyMatch(tag -> key.equals(tag.key()) && value.equals(tag.value())));
    }

    @Test
    void activatedAuthorityReplaysRootIssuanceToken() {
        String ca = create(UUID.randomUUID().toString());
        String csr = csrOf(ca);
        String token = UUID.randomUUID().toString();
        String issued = issue(ca, csr, rootTemplate(ca), token, 365);
        String certificate = issued(ca, issued).certificate();
        importCertificate(ca, certificate);
        assertEquals(issued, issue(ca, csr, rootTemplate(ca), token, 365));
        assertNotEquals(issued, issue(ca, csr, rootTemplate(ca), UUID.randomUUID().toString(), 365));
        assertEquals(certificate, issued(ca, issued).certificate());
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "cn-north-1", "us-gov-west-1"})
    void rootAndLeafCertificatesVerifyAcrossTheLifecycle(String region) throws Exception {
        pca = account.client(AcmPcaClient.builder(), Region.of(region));
        Instant started = Instant.now();
        String ca = create(UUID.randomUUID().toString());
        String partition = region.startsWith("cn-") ? "aws-cn"
                : region.startsWith("us-gov-") ? "aws-us-gov" : "aws";
        assertTrue(ca.startsWith("arn:" + partition + ":acm-pca:" + region + ":" + account.id() + ":"));
        String csr = csrOf(ca);
        PKCS10CertificationRequest request = readCsr(csr);
        assertTrue(request.isSignatureValid(new JcaContentVerifierProviderBuilder()
                .build(request.getSubjectPublicKeyInfo())));
        assertEquals("CN=" + NAME, request.getSubject().toString());
        X509Certificate root = activate(ca);
        assertEquals(root.getPublicKey(), readCertificate(pca.getCertificateAuthorityCertificate(
                input -> input.certificateAuthorityArn(ca)).certificate()).getPublicKey());
        assertNull(pca.getCertificateAuthorityCertificate(
                input -> input.certificateAuthorityArn(ca)).certificateChain());
        root.verify(root.getPublicKey());
        root.checkValidity();
        assertValidity(root, started, 365);
        assertTrue(root.getBasicConstraints() >= 0);
        assertTrue(root.getCriticalExtensionOIDs().containsAll(Set.of("2.5.29.19", "2.5.29.15")));
        assertTrue(root.getKeyUsage()[0] && root.getKeyUsage()[5] && root.getKeyUsage()[6]);
        assertNull(root.getExtendedKeyUsage());
        assertNotNull(root.getExtensionValue("2.5.29.14"));
        assertNull(root.getExtensionValue("2.5.29.35"));
        CertificateAuthority active = describe(ca);
        assertEquals("ACTIVE", active.statusAsString());
        assertEquals(root.getNotBefore().toInstant(), active.notBefore());
        assertEquals(root.getNotAfter().toInstant(), active.notAfter());

        KeyPair leafKey = keys(2048);
        String leafCsr = csr(leafKey, "CN=worker.internal", true);
        String leafArn = issue(ca, leafCsr, null, UUID.randomUUID().toString(), 2);
        GetCertificateResponse issued = issued(ca, leafArn);
        X509Certificate leaf = readCertificate(issued.certificate());
        assertEquals(issued(ca, leafArn).certificate(), issued.certificate());
        leaf.verify(root.getPublicKey());
        leaf.checkValidity();
        assertValidity(leaf, started, 2);
        assertFalse(leaf.getNotAfter().after(root.getNotAfter()));
        assertEquals(leafKey.getPublic(), leaf.getPublicKey());
        assertEquals(root.getSubjectX500Principal(), leaf.getIssuerX500Principal());
        assertEquals(-1, leaf.getBasicConstraints());
        assertFalse(leaf.getCriticalExtensionOIDs().contains("2.5.29.19"));
        assertTrue(leaf.getCriticalExtensionOIDs().contains("2.5.29.15"));
        assertNotNull(leaf.getExtensionValue("2.5.29.14"));
        assertNotNull(leaf.getExtensionValue("2.5.29.35"));
        assertEquals(Set.of("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2"), Set.copyOf(leaf.getExtendedKeyUsage()));
        assertEquals(List.of(List.of(2, "worker.internal")), new ArrayList<>(leaf.getSubjectAlternativeNames()));
        assertTrue(leaf.getKeyUsage()[0] && leaf.getKeyUsage()[2]);
        assertEquals(root, readCertificate(issued.certificateChain()));
        validatePath(root, leaf);
        Signature proof = Signature.getInstance("SHA256withRSA");
        proof.initSign(leafKey.getPrivate());
        proof.update(new byte[]{7, 3, 1});
        byte[] signature = proof.sign();
        proof.initVerify(leaf.getPublicKey());
        proof.update(new byte[]{7, 3, 1});
        assertTrue(proof.verify(signature));

        error("InvalidStateException", () -> pca.deleteCertificateAuthority(
                input -> input.certificateAuthorityArn(ca)));
        assertEquals(active, describe(ca));
        setStatus(ca, "DISABLED");
        CertificateAuthority disabled = describe(ca);
        error("InvalidStateException", () -> issue(ca, leafCsr, null, null, 1));
        assertEquals(disabled, describe(ca));
        setStatus(ca, "ACTIVE");
        assertEquals(issued.certificate(), issued(ca, leafArn).certificate());
        setStatus(ca, "DISABLED");
        pca.deleteCertificateAuthority(input -> input.certificateAuthorityArn(ca).permanentDeletionTimeInDays(7));
        CertificateAuthority deleted = describe(ca);
        assertEquals("DELETED", deleted.statusAsString());
        assertEquals(Duration.ofDays(7), Duration.between(deleted.lastStateChangeAt(), deleted.restorableUntil()));
        error("InvalidStateException", () -> issued(ca, leafArn));
        pca.restoreCertificateAuthority(input -> input.certificateAuthorityArn(ca));
        assertEquals("DISABLED", describe(ca).statusAsString());
        assertNull(describe(ca).restorableUntil());
        assertEquals(issued.certificate(), issued(ca, leafArn).certificate());
    }

    @Test
    void baseTemplatesIgnoreApiCertificateOverrides() throws Exception {
        String ca = create(null);
        String rootCsr = csrOf(ca);
        String rootPem = issueIgnoringApiPassthrough(ca, rootCsr, rootTemplate(ca), 100);
        X509Certificate root = readCertificate(rootPem);
        assertNull(root.getSubjectAlternativeNames());
        assertNull(root.getExtendedKeyUsage());
        assertTrue(root.getBasicConstraints() >= 0);
        assertTrue(root.getKeyUsage()[0] && root.getKeyUsage()[5] && root.getKeyUsage()[6]);
        importCertificate(ca, rootPem);
        String leafCsr = csr(keys(2048), "CN=worker.internal", true);
        for (boolean explicit : new boolean[]{false, true}) {
            String template = explicit ? rootTemplate(ca).replace("RootCACertificate", "EndEntityCertificate") : null;
            X509Certificate leaf = readCertificate(issueIgnoringApiPassthrough(ca, leafCsr, template, 2));
            assertEquals(List.of(List.of(2, "worker.internal")), new ArrayList<>(leaf.getSubjectAlternativeNames()));
            assertEquals(Set.of("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2"), Set.copyOf(leaf.getExtendedKeyUsage()));
            assertEquals(-1, leaf.getBasicConstraints());
            assertTrue(leaf.getKeyUsage()[0] && leaf.getKeyUsage()[2]);
            validatePath(root, leaf);
        }
        CertificateAuthority before = describe(ca);
        for (String variant : List.of("APIPassthrough", "APICSRPassthrough")) {
            String unsupported = rootTemplate(ca).replace("RootCACertificate", "EndEntityCertificate_" + variant);
            error("InvalidArgsException", () -> issue(ca, leafCsr, unsupported, null, 1));
            assertEquals(before, describe(ca));
        }
    }

    private String issueIgnoringApiPassthrough(String ca, String csr, String template, long days)
            throws Exception {
        CertificateAuthority before = describe(ca);
        long start = Instant.now().minusSeconds(3600).getEpochSecond();
        long end = Instant.now().plusSeconds(days * 86400).getEpochSecond();
        IssueCertificateRequest request = IssueCertificateRequest.builder().certificateAuthorityArn(ca)
                .csr(SdkBytes.fromUtf8String(csr)).signingAlgorithm("SHA256WITHRSA").templateArn(template)
                .validityNotBefore(validity -> validity.type("ABSOLUTE").value(start))
                .validity(validity -> validity.type("ABSOLUTE").value(end)).build();
        String originalArn = pca.issueCertificate(request).certificateArn();
        String overriddenArn = pca.issueCertificate(request.toBuilder()
                .apiPassthrough(api -> api.subject(subject -> subject.commonName("ignored.invalid")
                                .organization("ignored organization"))
                        .extensions(extensions -> extensions.subjectAlternativeNames(name -> name.dnsName("ignored.invalid"))
                                .keyUsage(usage -> usage.digitalSignature(false).keyEncipherment(false)
                                        .keyCertSign(false).crlSign(false).dataEncipherment(true))
                                .extendedKeyUsage(usage -> usage.extendedKeyUsageType("CODE_SIGNING")))).build())
                .certificateArn();
        assertNotEquals(originalArn, overriddenArn);
        GetCertificateResponse original = issued(ca, originalArn);
        GetCertificateResponse overridden = issued(ca, overriddenArn);
        X509Certificate expected = readCertificate(original.certificate());
        X509Certificate actual = readCertificate(overridden.certificate());
        assertEquals(readCsr(csr).getSubject(), new X509CertificateHolder(actual.getEncoded()).getSubject());
        assertEquals(expected.getSubjectX500Principal(), actual.getSubjectX500Principal());
        assertEquals(expected.getIssuerX500Principal(), actual.getIssuerX500Principal());
        assertEquals(expected.getPublicKey(), actual.getPublicKey());
        assertEquals(expected.getNotBefore(), actual.getNotBefore());
        assertEquals(expected.getNotAfter(), actual.getNotAfter());
        assertEquals(expected.getCriticalExtensionOIDs(), actual.getCriticalExtensionOIDs());
        assertEquals(expected.getNonCriticalExtensionOIDs(), actual.getNonCriticalExtensionOIDs());
        Set<String> extensions = new HashSet<>(expected.getCriticalExtensionOIDs());
        extensions.addAll(expected.getNonCriticalExtensionOIDs());
        for (String oid : extensions) {
            assertArrayEquals(expected.getExtensionValue(oid), actual.getExtensionValue(oid), oid);
        }
        assertEquals(original.certificateChain(), overridden.certificateChain());
        actual.verify(original.certificateChain() == null
                ? actual.getPublicKey() : readCertificate(original.certificateChain()).getPublicKey());
        assertEquals(before, describe(ca));
        return overridden.certificate();
    }

    @Test
    void anAuthorityWhoseCreateResponseIsLostIsFoundAndDeleted() {
        AcmPcaClient lossy = account.client(AcmPcaClient.builder().overrideConfiguration(config ->
                config.addExecutionInterceptor(new ExecutionInterceptor() {
                    @Override
                    public void afterExecution(Context.AfterExecution context, ExecutionAttributes attributes) {
                        throw new IllegalStateException("deliberate loss after the CA was created");
                    }
                })));
        assertThrows(RuntimeException.class, () -> lossy.createCertificateAuthority(createRequest(null).build()));
        List<CertificateAuthority> created = pca.listCertificateAuthorities().certificateAuthorities();
        assertEquals(1, created.size());
        deletePending(created.getFirst().arn());
    }

    @Test
    void aPendingAuthorityIsDeleted() {
        deletePending(create(UUID.randomUUID().toString()));
    }

    private void deletePending(String ca) {
        assertEquals("PENDING_CERTIFICATE", describe(ca).statusAsString());
        pca.deleteCertificateAuthority(input -> input.certificateAuthorityArn(ca).permanentDeletionTimeInDays(7));
        assertEquals("DELETED", describe(ca).statusAsString());
        assertNotNull(describe(ca).restorableUntil());
        error("InvalidStateException", () -> csrOf(ca));
    }

    @Test
    void failedImportsAndWrongRootCsrsPreserveBothAuthorities() throws Exception {
        String first = create(null);
        String second = create(null);
        CertificateAuthority firstBefore = describe(first);
        CertificateAuthority secondBefore = describe(second);
        String secondCsr = csrOf(second);
        String certificateArn = issue(second, secondCsr, rootTemplate(second), null, 100);
        String certificate = issued(second, certificateArn).certificate();
        error("CertificateMismatchException", () -> importCertificate(first, certificate));
        error("InvalidArgsException", () -> issue(first, secondCsr, rootTemplate(first), null, 100));
        error("MalformedCertificateException", () -> importCertificate(first, "not a certificate"));
        byte[] damaged = readCertificate(certificate).getEncoded();
        damaged[damaged.length - 1] ^= 1;
        String damagedPem = pem(new X509CertificateHolder(damaged));
        error("MalformedCertificateException", () -> importCertificate(second, damagedPem));
        assertEquals(firstBefore, describe(first));
        assertEquals(secondBefore, describe(second));
        assertEquals(certificate, issued(second, certificateArn).certificate());
        importCertificate(second, certificate);
        assertEquals("ACTIVE", describe(second).statusAsString());
        assertEquals(firstBefore, describe(first));
    }

    @Test
    void invalidCsrsAndOverlongValidityPreserveTheActiveIssuer() throws Exception {
        String ca = create(null);
        activate(ca);
        CertificateAuthority before = describe(ca);
        String csr = csr(keys(2048), "CN=valid.internal", false);
        String existing = issue(ca, csr, null, null, 1);
        String certificate = issued(ca, existing).certificate();
        error("MalformedCSRException", () -> issue(ca, "not a csr", null, null, 1));
        byte[] damaged = readCsr(csr).getEncoded();
        damaged[damaged.length - 1] ^= 1;
        String badSignature = pem(new PKCS10CertificationRequest(damaged));
        error("MalformedCSRException", () -> issue(ca, badSignature, null, null, 1));
        String weak = csr(keys(1024), "CN=weak.internal", false);
        error("InvalidArgsException", () -> issue(ca, weak, null, null, 1));
        String unnamed = csr(keys(2048), "", false);
        error("MalformedCSRException", () -> issue(ca, unnamed, null, null, 1));
        error("InvalidArgsException", () -> issue(ca, csr, null, null, 500));
        error("InvalidArgsException", () -> issue(ca, csr, null, null, -1));
        error("InvalidArgsException", () -> issue(ca, csr,
                rootTemplate(ca).replace("RootCACertificate", "SubordinateCACertificate_PathLen4"), null, 1));
        assertEquals(before, describe(ca));
        assertEquals(certificate, issued(ca, existing).certificate());
    }

    @Test
    void idempotencyPaginationAndForeignLookupsStayWithinTheirOwner() throws Exception {
        String token = UUID.randomUUID().toString();
        String ca = create(token);
        assertEquals(ca, create(token));
        activate(ca);
        String csr = csr(keys(2048), "CN=owned.internal", false);
        String leaf = issue(ca, csr, null, token, 1);
        assertEquals(leaf, issue(ca, csr, null, token, 1));
        String second = create(null);
        AcmPcaClient foreign = otherAccount.client(AcmPcaClient.builder());
        String foreignCa = foreign.createCertificateAuthority(createRequest(token).build())
                .certificateAuthorityArn();
        assertNotEquals(ca, foreignCa);
        CertificateAuthority before = describe(ca);
        AcmPcaClient wrongRegion = account.client(AcmPcaClient.builder(), Region.US_WEST_2);
        AcmPcaClient wrongPartition = account.client(AcmPcaClient.builder(), Region.CN_NORTH_1);
        for (AcmPcaClient other : List.of(foreign, wrongRegion, wrongPartition)) {
            error("ResourceNotFoundException", () -> other.describeCertificateAuthority(
                    input -> input.certificateAuthorityArn(ca)));
            error("ResourceNotFoundException", () -> other.getCertificateAuthorityCsr(
                    input -> input.certificateAuthorityArn(ca)));
            error("ResourceNotFoundException", () -> other.deleteCertificateAuthority(
                    input -> input.certificateAuthorityArn(ca)));
            error("ResourceNotFoundException", () -> other.updateCertificateAuthority(
                    input -> input.certificateAuthorityArn(ca).status("DISABLED")));
            error("ResourceNotFoundException", () -> other.getCertificate(
                    input -> input.certificateAuthorityArn(ca).certificateArn(leaf)));
        }
        error("ResourceNotFoundException", () -> issued(second, leaf));
        assertEquals(before, describe(ca));
        List<CertificateAuthority> firstPage = pca.listCertificateAuthorities(
                input -> input.maxResults(1)).certificateAuthorities();
        String next = pca.listCertificateAuthorities(input -> input.maxResults(1)).nextToken();
        assertEquals(1, firstPage.size());
        assertNotNull(next);
        List<CertificateAuthority> secondPage = pca.listCertificateAuthorities(
                input -> input.maxResults(1).nextToken(next)).certificateAuthorities();
        assertEquals(Set.of(ca, second), Set.of(firstPage.getFirst().arn(), secondPage.getFirst().arn()));
        assertNull(pca.listCertificateAuthorities(input -> input.maxResults(1).nextToken(next)).nextToken());
        error("InvalidNextTokenException", () -> foreign.listCertificateAuthorities(input -> input.nextToken(next)));
        error("InvalidNextTokenException", () -> wrongRegion.listCertificateAuthorities(input -> input.nextToken(next)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"elliptic", "short-lived", "crl", "ocsp", "csr-extensions"})
    void unsupportedCreateFeaturesDoNotCreateAnAuthority(String feature) {
        CreateCertificateAuthorityRequest.Builder request = createRequest(null);
        switch (feature) {
            case "elliptic" -> request.certificateAuthorityConfiguration(config -> config.keyAlgorithm("EC_prime256v1")
                    .signingAlgorithm("SHA256WITHECDSA").subject(subject -> subject.commonName(NAME)));
            case "short-lived" -> request.usageMode("SHORT_LIVED_CERTIFICATE");
            case "crl" -> request.revocationConfiguration(config -> config.crlConfiguration(crl -> crl.enabled(true)));
            case "ocsp" -> request.revocationConfiguration(config -> config.ocspConfiguration(ocsp -> ocsp.enabled(true)));
            case "csr-extensions" -> request.certificateAuthorityConfiguration(config -> config.keyAlgorithm("RSA_2048")
                    .signingAlgorithm("SHA256WITHRSA").subject(subject -> subject.commonName(NAME))
                    .csrExtensions(extensions -> extensions.keyUsage(usage -> usage.keyCertSign(true))));
            default -> fail(feature);
        }
        error("InvalidArgsException", () -> pca.createCertificateAuthority(request.build()));
        assertTrue(pca.listCertificateAuthorities().certificateAuthorities().isEmpty());
    }

    private static void assertValidity(X509Certificate certificate, Instant issued, int days) {
        assertTrue(Duration.between(issued.minusSeconds(3600), certificate.getNotBefore().toInstant()).abs()
                .toSeconds() < 120);
        assertTrue(Duration.between(issued.plus(Duration.ofDays(days)), certificate.getNotAfter().toInstant()).abs()
                .toSeconds() < 120);
    }

    private static void validatePath(X509Certificate root, X509Certificate leaf) throws Exception {
        PKIXParameters validation = new PKIXParameters(Set.of(new TrustAnchor(root, null)));
        validation.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(
                CertificateFactory.getInstance("X.509").generateCertPath(List.of(leaf)), validation);
    }

    private static void error(String code, Executable action) {
        AwsSdkErrors.assertAwsError(code, 400, action);
    }

    private static KeyPair keys(int bits) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(bits);
        return generator.generateKeyPair();
    }

    private static String csr(KeyPair keys, String subject, boolean san) throws Exception {
        JcaPKCS10CertificationRequestBuilder builder = new JcaPKCS10CertificationRequestBuilder(
                new X500Name(subject), keys.getPublic());
        if (san) {
            ExtensionsGenerator extensions = new ExtensionsGenerator();
            extensions.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(new GeneralName(GeneralName.dNSName, "worker.internal")));
            builder.addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, extensions.generate());
        }
        return pem(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
    }

    private static PKCS10CertificationRequest readCsr(String text) throws Exception {
        try (PEMParser parser = new PEMParser(new StringReader(text))) {
            return assertInstanceOf(PKCS10CertificationRequest.class, parser.readObject());
        }
    }

    private static X509Certificate readCertificate(String text) throws Exception {
        try (PEMParser parser = new PEMParser(new StringReader(text))) {
            return new JcaX509CertificateConverter().getCertificate(
                    assertInstanceOf(X509CertificateHolder.class, parser.readObject()));
        }
    }

    private static String pem(Object object) throws Exception {
        try (StringWriter text = new StringWriter(); JcaPEMWriter writer = new JcaPEMWriter(text)) {
            writer.writeObject(object);
            writer.flush();
            return text.toString();
        }
    }

    private static CreateCertificateAuthorityRequest.Builder createRequest(String token) {
        return CreateCertificateAuthorityRequest.builder().certificateAuthorityType("ROOT").idempotencyToken(token)
                .certificateAuthorityConfiguration(config -> config.keyAlgorithm("RSA_2048")
                        .signingAlgorithm("SHA256WITHRSA").subject(subject -> subject.commonName(NAME)));
    }

    private String create(String token) {
        return pca.createCertificateAuthority(createRequest(token).build()).certificateAuthorityArn();
    }

    private static String rootTemplate(String ca) {
        return "arn:" + ca.split(":")[1] + ":acm-pca:::template/RootCACertificate/V1";
    }

    private String issue(String ca, String csr, String template, String token, long days) {
        return pca.issueCertificate(input -> input.certificateAuthorityArn(ca).csr(SdkBytes.fromUtf8String(csr))
                .signingAlgorithm("SHA256WITHRSA").templateArn(template).idempotencyToken(token)
                .validity(validity -> validity.type("DAYS").value(days))).certificateArn();
    }

    private String csrOf(String ca) {
        return pca.getCertificateAuthorityCsr(input -> input.certificateAuthorityArn(ca)).csr();
    }

    private GetCertificateResponse issued(String ca, String certificateArn) {
        return pca.getCertificate(input -> input.certificateAuthorityArn(ca).certificateArn(certificateArn));
    }

    private void importCertificate(String ca, String certificate) {
        pca.importCertificateAuthorityCertificate(input -> input
                .certificateAuthorityArn(ca).certificate(SdkBytes.fromUtf8String(certificate)));
    }

    private void setStatus(String ca, String status) {
        pca.updateCertificateAuthority(input -> input.certificateAuthorityArn(ca).status(status));
    }

    private X509Certificate activate(String ca) throws Exception {
        String root = issued(ca, issue(ca, csrOf(ca), rootTemplate(ca), null, 365)).certificate();
        importCertificate(ca, root);
        return readCertificate(root);
    }

    private CertificateAuthority describe(String ca) {
        return pca.describeCertificateAuthority(input -> input.certificateAuthorityArn(ca)).certificateAuthority();
    }
}
