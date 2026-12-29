package io.floci.aws.services.acm;

import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.CertificateDetail;
import software.amazon.awssdk.services.acm.model.CertificateTransparencyLoggingPreference;
import software.amazon.awssdk.services.acm.model.RequestCertificateRequest;
import software.amazon.awssdk.services.acm.model.Tag;
import software.amazon.awssdk.services.acm.model.ValidationMethod;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The policies of the ACM user guide's page "Use condition keys with ACM" decide on what a certificate is requested
 * with, and {@code acm:CertificateKeyPairOrigin} on whether the certificate a request names was imported.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AcmConditionKeysIamIntegrationTest {

    private static final String ALL = "{\"Effect\":\"Allow\",\"Action\":\"acm:*\",\"Resource\":\"*\"}";
    private static final String AUTHORITY =
            "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/12345678-1234-1234-1234-123456789012";
    private static final Tag TEAM = Tag.builder().key("team").value("web").build();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    CertificateGenerator generator;

    /** "Restricting validation method": a request that gives none counts as one by email. */
    @Test
    void aRequestIsRefusedByTheMethodItValidatesWith() throws Exception {
        asUser(List.of(ALL, deny("StringLike", "acm:ValidationMethod", "\"EMAIL\"")), user -> {
            assertDenied(() -> request(user, r -> r.validationMethod(ValidationMethod.EMAIL)));
            assertDenied(() -> request(user, r -> { }));
            request(user, r -> r.validationMethod(ValidationMethod.DNS));
        });
    }

    /** A key holds the text of the request, so ACM takes no other spelling of a value that a policy denies. */
    @Test
    void aValueIsTakenByItsExactNameAlone() throws Exception {
        asUser(List.of(ALL, deny("StringEquals", "acm:ValidationMethod", "\"EMAIL\""),
                deny("StringEquals", "acm:CertificateTransparencyLogging", "\"DISABLED\""),
                deny("StringEquals", "acm:KeyAlgorithm", "\"EC_prime256v1\"")), user -> {
            Consumer<RequestCertificateRequest.Builder> dns = r -> r.validationMethod(ValidationMethod.DNS);
            for (String logging : List.of("DISABLED", "disabled")) {
                assertAwsError(logging.equals("DISABLED") ? "AccessDeniedException" : "ValidationException", 400,
                        () -> request(user, dns.andThen(r -> r.options(o -> o
                                .certificateTransparencyLoggingPreference(logging)))));
            }
            for (String algorithm : List.of("ec_prime256v1", "EC-prime256v1", "RSA-2048", "RSA_2049")) {
                assertInvalid(() -> request(user, dns.andThen(r -> r.keyAlgorithm(algorithm))));
            }
            assertDenied(() -> request(user, dns.andThen(r -> r.keyAlgorithm("EC_prime256v1"))));
            assertInvalid(() -> request(user, r -> r.validationMethod("email")));
            assertInvalid(() -> request(user, r -> r.validationMethod("dns")));
            request(user, dns.andThen(r -> r.keyAlgorithm("RSA_2048")));
        });
    }

    /** "Preventing wildcard domains" and "Restricting certificate domains", of the name and of each other name. */
    @Test
    void aRequestIsRefusedByAnyNameItIsFor() throws Exception {
        asUser(List.of(ALL, deny("ForAnyValue:StringLike", "acm:DomainNames", "[\"${*}.*\"]")), user -> {
            assertDenied(() -> request(user, r -> r.domainName("*.example.com")));
            assertDenied(() -> request(user, r -> r.subjectAlternativeNames("www.example.com", "*.example.com")));
            request(user, r -> r.subjectAlternativeNames("www.example.com"));
        });
        asUser(List.of(ALL, deny("ForAnyValue:StringNotLike", "acm:DomainNames", "[\"*.amazonaws.com\"]")), user -> {
            assertDenied(() -> request(user, r -> r.domainName("a.amazonaws.com")
                    .subjectAlternativeNames("b.example.com")));
            request(user, r -> r.domainName("a.amazonaws.com").subjectAlternativeNames("b.amazonaws.com"));
        });
    }

    /** "Restricting certificate authority": to public certificates alone, and to those of one authority. */
    @Test
    void aRequestIsRefusedByTheAuthorityItNames() throws Exception {
        asUser(List.of(ALL, deny("Null", "acm:CertificateAuthority", "\"false\"")), user -> {
            assertDenied(() -> request(user, r -> r.certificateAuthorityArn(AUTHORITY)));
            request(user, r -> { });
        });
        asUser(List.of(ALL, deny("StringNotLike", "acm:CertificateAuthority", "\"" + AUTHORITY + "\"")), user -> {
            assertDenied(() -> request(user, r -> r.certificateAuthorityArn(AUTHORITY.replace("/1", "/2"))));
            assertDenied(() -> request(user, r -> { }));
            request(user, r -> r.certificateAuthorityArn(AUTHORITY));
        });
    }

    @Test
    void aRequestLogsToTransparencyLogsUnlessItSaysOtherwise() throws Exception {
        asUser(List.of("""
                {"Effect":"Allow","Action":"acm:RequestCertificate","Resource":"*",
                 "Condition":{"StringEquals":{"acm:CertificateTransparencyLogging":"ENABLED"}}}"""), user -> {
            assertDenied(() -> request(user, r -> r.options(o -> o.certificateTransparencyLoggingPreference(
                    CertificateTransparencyLoggingPreference.DISABLED))));
            request(user, r -> { });
        });
    }

    /** "For RequestCertificate, the value is always AWS_MANAGED"; else it is the certificate's own. */
    @Test
    void anImportedCertificateIsToldFromOneAcmMade() throws Exception {
        String imported = imported();
        String own = "\"Condition\":{\"StringEquals\":{\"acm:CertificateKeyPairOrigin\":\"AWS_MANAGED\"}}";
        asUser(List.of("{\"Effect\":\"Allow\",\"Action\":[\"acm:RequestCertificate\",\"acm:AddTagsToCertificate\","
                + "\"acm:DeleteCertificate\"],\"Resource\":\"*\"," + own + "}"), user -> {
            String made = request(user, r -> r.tags(TEAM));
            user.addTagsToCertificate(r -> r.certificateArn(made).tags(TEAM));
            assertDenied(() -> user.addTagsToCertificate(r -> r.certificateArn(imported).tags(TEAM)));
            assertDenied(() -> user.deleteCertificate(r -> r.certificateArn(imported)));
            assertEquals("AWS_MANAGED", described(made).certificateKeyPairOriginAsString());
        });
        assertEquals("CUSTOMER_PROVIDED", described(imported).certificateKeyPairOriginAsString());
    }

    private static void assertInvalid(Executable call) {
        assertAwsError("ValidationException", 400, call);
    }

    private static void assertDenied(Executable call) {
        assertAwsError("AccessDeniedException", 400, call);
    }

    private static String deny(String operator, String key, String values) {
        return "{\"Effect\":\"Deny\",\"Action\":\"acm:RequestCertificate\",\"Resource\":\"*\",\"Condition\":{\""
                + operator + "\":{\"" + key + "\":" + values + "}}}";
    }

    /** The certificate {@code user} requests for example.com, with what {@code more} changes. */
    private String request(AcmClient user, Consumer<RequestCertificateRequest.Builder> more) {
        String arn = user.requestCertificate(r -> more.accept(r.domainName("example.com"))).certificateArn();
        cleanup.register(() -> admin(client -> client.deleteCertificate(r -> r.certificateArn(arn))));
        return arn;
    }

    private String imported() {
        CertificateGenerator.GeneratedCertificate made = generator.generateSelfSignedCertificate(
                "imported.example.com", List.of(), KeyAlgorithm.EC_prime256v1);
        String[] arn = new String[1];
        admin(client -> arn[0] = client.importCertificate(r -> r
                .certificate(SdkBytes.fromUtf8String(made.certificatePem()))
                .privateKey(SdkBytes.fromUtf8String(made.privateKeyPem()))).certificateArn());
        cleanup.register(() -> admin(client -> client.deleteCertificate(r -> r.certificateArn(arn[0]))));
        return arn[0];
    }

    private CertificateDetail described(String arn) {
        CertificateDetail[] detail = new CertificateDetail[1];
        admin(client -> detail[0] = client.describeCertificate(r -> r.certificateArn(arn)).certificate());
        return detail[0];
    }

    private void admin(Consumer<AcmClient> body) {
        try (AcmClient admin = AwsTestClients.create(AcmClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            body.accept(admin);
        }
    }

    private void asUser(List<String> statements, Consumer<AcmClient> body) throws Exception {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "acm-keys-", "p", policy);
                AcmClient client = AwsTestClients.create(AcmClient.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            body.accept(client);
        }
    }
}
