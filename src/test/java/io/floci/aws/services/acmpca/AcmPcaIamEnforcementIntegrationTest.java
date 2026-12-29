package io.floci.aws.services.acmpca;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.parsing.Parser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.CertificateAuthority;
import software.amazon.awssdk.services.acmpca.model.Tag;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@Timeout(120)
class AcmPcaIamEnforcementIntegrationTest {
    private static final String ROOT_TEMPLATE = "arn:aws:acm-pca:::template/RootCACertificate/V1";
    private static final String LEAF_TEMPLATE = "arn:aws:acm-pca:::template/EndEntityCertificate/V1";
    private static final String DELETE = "acm-pca:DeleteCertificateAuthority";
    private static final String ISSUE = "acm-pca:IssueCertificate";
    private static final Tag PROD = tag("prod");

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final AcmPcaClient root = account.client(AcmPcaClient.builder());

    @Test
    void grantsAndExplicitDeniesOfOneAuthorityApplyBeforeStateChanges() {
        String first = create(root);
        String second = create(root);
        CertificateAuthority original = describe(root, first);
        String onFirst = statement("Allow", "acm-pca:*", first);
        AcmPcaClient scoped = caller(onFirst);
        AcmPcaClient denied = caller("");
        AcmPcaClient explicitDeny = caller(statement("Allow", "acm-pca:*", "*") + ","
                + statement("Deny", DELETE, first));

        assertEquals(original, describe(scoped, first));
        assertTrue(csr(scoped, first).contains("BEGIN CERTIFICATE REQUEST"));
        assertDenied(() -> describe(scoped, second));
        assertDeniedInJson(account.user(policyOf(onFirst)), second);
        assertDenied(() -> create(scoped));
        assertDenied(() -> csr(denied, first));
        assertDenied(() -> delete(explicitDeny, first));
        assertEquals(original, describe(root, first));
        assertEquals(2, root.listCertificateAuthorities().certificateAuthorities().size());
    }

    @Test
    void conditionsOnTheAuthoritysTagsFollowTheTagsOfTheMoment() {
        String first = create(root);
        String second = create(root);
        tag(first, PROD);
        AcmPcaClient allowed = caller(onProd("Allow", "acm-pca:DescribeCertificateAuthority"));
        AcmPcaClient denied = caller(statement("Allow", "acm-pca:*", "*") + "," + onProd("Deny", DELETE));
        CertificateAuthority original = describe(root, first);

        assertDenied(() -> delete(denied, first));
        assertEquals(original, describe(root, first));
        assertEquals(original, describe(allowed, first));
        assertDenied(() -> describe(allowed, second));
        tag(first, tag("dev"));
        assertDenied(() -> describe(allowed, first));
        tag(second, PROD);
        assertDenied(() -> delete(denied, second));
        root.untagCertificateAuthority(request -> request.certificateAuthorityArn(second)
                .tags(Tag.builder().key(PROD.key()).build()));
        delete(denied, second);
        assertEquals("DELETED", describe(root, second).statusAsString());
        assertEquals(original, describe(root, first));
    }

    @Test
    void conditionsOnTheTemplateSeeTheOneThatAppliesWithoutAName() {
        String arn = create(root);
        String csr = csr(root, arn);
        AcmPcaClient scoped = caller(statement("Allow", "acm-pca:*", arn));
        AcmPcaClient roots = caller(onTemplate("Allow", arn, ROOT_TEMPLATE));
        AcmPcaClient leaves = caller(statement("Allow", ISSUE, arn) + "," + onTemplate("Deny", arn, ROOT_TEMPLATE));
        AcmPcaClient defaults = caller(onTemplate("Allow", arn, LEAF_TEMPLATE));
        CertificateAuthority pending = describe(root, arn);

        assertDenied(() -> issue(roots, arn, csr, null, 1));
        assertDenied(() -> issue(leaves, arn, csr, ROOT_TEMPLATE, 2));
        assertEquals(pending, describe(root, arn));
        String certificateArn = issue(roots, arn, csr, ROOT_TEMPLATE, 2);
        String certificate = certificate(root, arn, certificateArn);
        root.importCertificateAuthorityCertificate(request -> request.certificateAuthorityArn(arn)
                .certificate(SdkBytes.fromUtf8String(certificate)));
        String leaf = issue(defaults, arn, csr, null, 1);
        assertNotEquals(certificateArn, leaf);
        assertTrue(certificate(root, arn, leaf).contains("BEGIN CERTIFICATE"));
        assertDenied(() -> issue(leaves, arn, csr, ROOT_TEMPLATE, 2));
        assertEquals(certificate, certificate(root, arn, certificateArn));
        assertEquals(certificate(root, arn, leaf), certificate(scoped, arn, leaf));
    }

    @Test
    void creatingWithTagsNeedsThePermissionToTag() {
        String create = statement("Allow", "acm-pca:CreateCertificateAuthority", "*") + ",";
        String authorities = "arn:aws:acm-pca:us-east-1:" + account.id() + ":certificate-authority/";
        AcmPcaClient allowed = caller(create + statement("Allow", "acm-pca:TagCertificateAuthority", authorities + "*"));
        AcmPcaClient denied = caller(create
                + statement("Allow", "acm-pca:TagCertificateAuthority", authorities + "unrelated"));

        assertDenied(() -> create(denied, PROD));
        assertEquals(List.of(), root.listCertificateAuthorities().certificateAuthorities());
        String arn = create(allowed, PROD);
        assertEquals(List.of(PROD), root.listTags(request -> request.certificateAuthorityArn(arn)).tags());
    }

    private AcmPcaClient caller(String statements) {
        return account.userClient(AcmPcaClient.builder(), policyOf(statements));
    }

    private static String onProd(String effect, String action) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/Environment":"prod"}}}""".formatted(effect, action);
    }

    private static String onTemplate(String effect, String arn, String template) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"%s",
                "Condition":{"ArnEquals":{"acm-pca:TemplateArn":"%s"}}}""".formatted(effect, ISSUE, arn, template);
    }

    private static Tag tag(String environment) {
        return Tag.builder().key("Environment").value(environment).build();
    }

    private void tag(String arn, Tag tag) {
        root.tagCertificateAuthority(request -> request.certificateAuthorityArn(arn).tags(tag));
    }

    private static String create(AcmPcaClient client, Tag... tags) {
        return client.createCertificateAuthority(request -> {
            request.certificateAuthorityType("ROOT").idempotencyToken(UUID.randomUUID().toString())
                    .certificateAuthorityConfiguration(configuration -> configuration.keyAlgorithm("RSA_2048")
                            .signingAlgorithm("SHA256WITHRSA").subject(subject -> subject.commonName("access")));
            if (tags.length > 0) {
                request.tags(tags);
            }
        }).certificateAuthorityArn();
    }

    private static CertificateAuthority describe(AcmPcaClient client, String arn) {
        return client.describeCertificateAuthority(request -> request.certificateAuthorityArn(arn)).certificateAuthority();
    }

    private static void delete(AcmPcaClient client, String arn) {
        client.deleteCertificateAuthority(request -> request.certificateAuthorityArn(arn).permanentDeletionTimeInDays(7));
    }

    private static String csr(AcmPcaClient client, String arn) {
        return client.getCertificateAuthorityCsr(request -> request.certificateAuthorityArn(arn)).csr();
    }

    private static String certificate(AcmPcaClient client, String arn, String certificateArn) {
        return client.getCertificate(request -> request.certificateAuthorityArn(arn).certificateArn(certificateArn))
                .certificate();
    }

    private static String issue(AcmPcaClient client, String arn, String csr, String template, long days) {
        return client.issueCertificate(request -> request.certificateAuthorityArn(arn).csr(SdkBytes.fromUtf8String(csr))
                .signingAlgorithm("SHA256WITHRSA").templateArn(template)
                .validity(validity -> validity.type("DAYS").value(days))).certificateArn();
    }

    /** The SDK speaks RPC v2 CBOR, which has 403 for a denial. */
    private static void assertDenied(Executable call) {
        assertAwsError("AccessDeniedException", 403, call);
    }

    /** The JSON protocol has 400. */
    private static void assertDeniedInJson(AccessKey key, String arn) {
        given().contentType("application/x-amz-json-1.1").header("Authorization", auth(key.accessKeyId(), "acm-pca"))
                .header("X-Amz-Target", "ACMPrivateCA.DescribeCertificateAuthority")
                .body(("{\"CertificateAuthorityArn\":\"" + arn + "\"}").getBytes(StandardCharsets.UTF_8))
                .post("/").then().statusCode(400).parser("application/x-amz-json-1.1", Parser.JSON)
                .body("__type", equalTo("AccessDeniedException"));
    }
}
