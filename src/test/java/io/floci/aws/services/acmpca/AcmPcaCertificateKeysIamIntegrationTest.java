package io.floci.aws.services.acmpca;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.parsing.Parser;
import io.restassured.response.ValidatableResponse;
import org.bouncycastle.asn1.DERIA5String;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.GeneralName;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.AcmPcaException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Base64;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code IssueCertificate} is decided on by the certificate it asks for, as the guide's example policies do. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AcmPcaCertificateKeysIamIntegrationTest {

    private static final String ACCOUNT = "811234567893";
    private static final String TEMPLATES = "arn:aws:acm-pca:::template/";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private KeyPair key;
    private AcmPcaClient admin;
    private String authority;

    @BeforeEach
    void authority() throws Exception {
        key = CertificateRequests.key();
        admin = client(ACCOUNT);
        authority = admin.createCertificateAuthority(request -> request.certificateAuthorityType("ROOT")
                .certificateAuthorityConfiguration(ca -> ca.keyAlgorithm("RSA_2048").signingAlgorithm("SHA256WITHRSA")
                        .subject(subject -> subject.commonName("Example Root")))).certificateAuthorityArn();
        String own = admin.getCertificateAuthorityCsr(request -> request.certificateAuthorityArn(authority)).csr();
        String certificate = certificate(issue(admin, own, "RootCACertificate/V1", 3650));
        admin.importCertificateAuthorityCertificate(request -> request.certificateAuthorityArn(authority)
                .certificate(SdkBytes.fromUtf8String(certificate)));
        cleanup.register(() -> {
            admin.updateCertificateAuthority(request -> request.certificateAuthorityArn(authority).status("DISABLED"));
            admin.deleteCertificateAuthority(request -> request.certificateAuthorityArn(authority)
                    .permanentDeletionTimeInDays(7));
        });
    }

    /** The guide's policy "allows a certificate only when its SAN extension has exactly one entry" in example.com. */
    @Test
    void aCertificateIsIssuedForTheNamesThePolicyAllows() throws Exception {
        String user = user("""
                {"Effect": "Allow", "Action": "acm-pca:IssueCertificate", "Resource": "*", "Condition": {
                  "Null": {"acm-pca:x509SAN/DNS": "false", "acm-pca:x509SAN/IP": "true", "acm-pca:x509SAN/URI": "true",
                           "acm-pca:x509SAN/RFC822": "true", "acm-pca:x509SAN/Name/CN": "true"},
                  "NumericEquals": {"acm-pca:x509SAN/count": "1"},
                  "ForAllValues:StringLike": {"acm-pca:x509SAN/DNS": ["example.com", "*.example.com"],
                                              "acm-pca:x509Subject/CN": ["example.com", "*.example.com"]}}}""");
        AcmPcaClient caller = client(user);
        X500Name subject = new X500Name("CN=www.example.com");
        String allowed = csr(subject, dns("WWW.Example.com."));

        assertTrue(certificate(issue(caller, allowed, null, 30)).contains("BEGIN CERTIFICATE"));
        assertDenied(() -> issue(caller, csr(subject, dns("www.example.org")), null, 30));
        assertDenied(() -> issue(caller, csr(subject, dns("a.example.com"), dns("b.example.com")), null, 30));
        assertDenied(() -> issue(caller, csr(subject, new GeneralName(GeneralName.iPAddress, "10.0.0.7")), null, 30));
        assertDenied(() -> issue(caller, csr(new X500Name("CN=www.example.org"), dns("www.example.com")), null, 30));
        assertDenied(() -> issue(caller, csr(subject), null, 30));

        issueAsJson(user, csr(subject, dns("www.example.org"))).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        issueAsJson(user, allowed).statusCode(200);
    }

    @Test
    void aCaCertificateAndALongLivedOneAreRefusedByThePolicyThatForbidsThem() throws Exception {
        AcmPcaClient caller = client(user("{\"Effect\": \"Allow\", \"Action\": \"*\", \"Resource\": \"*\"}, "
                + denied("Bool", "acm-pca:x509Ext/BasicConstraints/CA", "true") + ", "
                + denied("NumericGreaterThan", "acm-pca:x509Validity/durationDays", "90")));
        String csr = csr(new X500Name("CN=www.example.com"));

        assertDenied(() -> issue(caller, csr, "SubordinateCACertificate_PathLen0/V1", 30));
        assertDenied(() -> issue(caller, csr, null, 91));
        issue(caller, csr, null, 90);
        issue(admin, csr, "SubordinateCACertificate_PathLen0/V1", 91);
    }

    @Test
    void aNameThePolicyCouldNotBeToldIsRefused() throws Exception {
        String csr = csr(new X500Name("CN=www.example.com"),
                new GeneralName(GeneralName.dNSName, new DERIA5String("www.example.com\u0000")));

        AcmPcaException refused = assertThrows(AcmPcaException.class, () -> issue(admin, csr, null, 30));

        assertEquals("MalformedCSRException", refused.awsErrorDetails().errorCode());
    }

    private String csr(X500Name subject, GeneralName... names) throws Exception {
        return CertificateRequests.csr(key, subject, names);
    }

    private static GeneralName dns(String name) {
        return new GeneralName(GeneralName.dNSName, name);
    }

    private String issue(AcmPcaClient client, String csr, String template, long days) {
        return client.issueCertificate(request -> request.certificateAuthorityArn(authority)
                .csr(SdkBytes.fromUtf8String(csr)).signingAlgorithm("SHA256WITHRSA")
                .templateArn(template == null ? null : TEMPLATES + template)
                .validity(validity -> validity.type("DAYS").value(days))).certificateArn();
    }

    private String certificate(String arn) {
        return admin.getCertificate(request -> request.certificateAuthorityArn(authority).certificateArn(arn))
                .certificate();
    }

    /** The SDK sends CBOR, the CLI JSON. */
    private ValidatableResponse issueAsJson(String user, String csr) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("Authorization", auth(user, "acm-pca"))
                .header("X-Amz-Target", "ACMPrivateCA.IssueCertificate")
                .body(("{\"CertificateAuthorityArn\": \"" + authority + "\", \"SigningAlgorithm\": \"SHA256WITHRSA\", "
                        + "\"Validity\": {\"Type\": \"DAYS\", \"Value\": 30}, \"Csr\": \"" + Base64.getEncoder()
                        .encodeToString(csr.getBytes(StandardCharsets.US_ASCII)) + "\"}")
                        .getBytes(StandardCharsets.US_ASCII))
                .post("/").then().parser("application/x-amz-json-1.1", Parser.JSON);
    }

    private static String denied(String operator, String key, String value) {
        return "{\"Effect\": \"Deny\", \"Action\": \"acm-pca:IssueCertificate\", \"Resource\": \"*\", \"Condition\": {\""
                + operator + "\": {\"" + key + "\": \"" + value + "\"}}}";
    }

    private String user(String statements) {
        String name = "pca-certificates-" + UUID.randomUUID();
        String user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), name, "certificates",
                EnforcementFixtures.policyOf(statements));
        return user;
    }

    private AcmPcaClient client(String accessKeyId) {
        return AwsTestClients.create(AcmPcaClient.builder(), accessKeyId, Region.US_EAST_1, endpoint);
    }

    private static void assertDenied(Issue call) {
        AcmPcaException denied = assertThrows(AcmPcaException.class, call::run);
        assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode(), denied.getMessage());
    }

    private interface Issue {
        void run() throws Exception;
    }
}
