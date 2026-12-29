package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack issues from an authority, activates it and disables it only as its caller may on that authority. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAcmPcaCertificateIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ROOT_TEMPLATE = "arn:aws:acm-pca:::template/RootCACertificate/V1";

    private AcmPcaClient pca;
    private String authority;
    private String csr;

    @BeforeEach
    void authority() {
        pca = AwsTestClients.create(AcmPcaClient.builder(), account, Region.US_EAST_1);
        authority = pca.createCertificateAuthority(request -> request.certificateAuthorityType("ROOT")
                .certificateAuthorityConfiguration(ca -> ca.keyAlgorithm("RSA_2048").signingAlgorithm("SHA256WITHRSA")
                        .subject(subject -> subject.commonName("Example Root")))).certificateAuthorityArn();
        csr = pca.getCertificateAuthorityCsr(request -> request.certificateAuthorityArn(authority)).csr();
    }

    @AfterEach
    void close() {
        pca.close();
    }

    @Test
    void aCertificateIsAskedForWithItsTemplate() {
        String issue = "acm-pca:IssueCertificate";
        String template = resource("AWS::ACMPCA::Certificate", "\"CertificateAuthorityArn\": \"" + authority
                + "\", \"CertificateSigningRequest\": \"" + escaped(csr) + "\", \"SigningAlgorithm\": \"SHA256WITHRSA\", "
                + "\"TemplateArn\": \"" + ROOT_TEMPLATE + "\", \"Validity\": {\"Type\": \"YEARS\", \"Value\": 5}");
        String read = allow("acm-pca:GetCertificate");
        assertCreateRefused(caller(STACKS_ONLY, read), template, issue, authority);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, read, issuing("arn:aws:acm-pca:::template/EndEntityCertificate/V1")),
                template, issue, authority);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, issuing(ROOT_TEMPLATE)), template, "acm-pca:GetCertificate",
                authority);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, read, issuing(ROOT_TEMPLATE)), template, "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, read), template.replace("\"Value\": 5", "\"Value\": 6"), issue);
        deleteStack(caller(STACKS_ONLY));
    }

    /** With the template the service takes where the stack names none. */
    @Test
    void aCertificateIsAskedForWithWhatItCertifies() {
        String issue = "acm-pca:IssueCertificate";
        String certificate = "\"CertificateAuthorityArn\": \"" + authority + "\", \"CertificateSigningRequest\": \""
                + escaped(csr) + "\", \"SigningAlgorithm\": \"SHA256WITHRSA\", "
                + "\"Validity\": {\"Type\": \"YEARS\", \"Value\": 5}";
        String selfSigned = resource("AWS::ACMPCA::Certificate",
                "\"TemplateArn\": \"" + ROOT_TEMPLATE + "\", " + certificate);

        assertCreateRefused(caller(STACKS_ONLY, allow("acm-pca:*"), denied("NumericGreaterThan",
                "acm-pca:x509Validity/durationDays", "365")), selfSigned, issue, authority);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("acm-pca:*"), denied("ArnEquals", "acm-pca:TemplateArn",
                "arn:aws:acm-pca:::template/EndEntityCertificate/V1")),
                resource("AWS::ACMPCA::Certificate", certificate), issue, authority);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("acm-pca:*"), denied("ForAnyValue:StringNotEquals",
                "acm-pca:x509Subject/CN", "Example Root")), selfSigned, "CREATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY));
    }

    @Test
    void anActivationIsAskedForOnItsAuthority() {
        String importing = "acm-pca:ImportCertificateAuthorityCertificate";
        String updating = "acm-pca:UpdateCertificateAuthority";
        String certificate = selfSigned(5);

        assertCreateRefused(caller(STACKS_ONLY, allow(updating)), activation(certificate, "ACTIVE"), importing,
                authority);
        assertEquals("PENDING_CERTIFICATE", status());
        deleteStack(root);
        Map<String, String> importer = caller(STACKS_ONLY, statement("Allow", importing, authority));
        deploy("CreateStack", importer, activation(certificate, "ACTIVE"), "CREATE_COMPLETE");
        assertEquals("ACTIVE", status());

        assertUpdateRefused(caller(STACKS_ONLY, allow(updating)), activation(selfSigned(6), "ACTIVE"), importing);
        assertUpdateRefused(importer, activation(certificate, "DISABLED"), updating);
        cfn("DeleteStack", importer).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertEquals("ACTIVE", status());

        deleteStack(caller(STACKS_ONLY, statement("Allow", updating, authority)));
        assertEquals("DISABLED", status());
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action + " on resource: " + authority));
    }

    /** A certificate for the authority's own CSR, which nothing has installed yet. */
    private String selfSigned(long years) {
        String issued = pca.issueCertificate(request -> request.certificateAuthorityArn(authority)
                .csr(SdkBytes.fromUtf8String(csr)).signingAlgorithm("SHA256WITHRSA").templateArn(ROOT_TEMPLATE)
                .validity(validity -> validity.type("YEARS").value(years))).certificateArn();
        return pca.getCertificate(request -> request.certificateAuthorityArn(authority).certificateArn(issued))
                .certificate();
    }

    private String issuing(String template) {
        return "{\"Effect\": \"Allow\", \"Action\": \"acm-pca:IssueCertificate\", \"Resource\": \"" + authority
                + "\", \"Condition\": {\"StringEquals\": {\"acm-pca:TemplateArn\": \"" + template + "\"}}}";
    }

    private static String denied(String operator, String key, String value) {
        return "{\"Effect\": \"Deny\", \"Action\": \"acm-pca:IssueCertificate\", \"Resource\": \"*\", "
                + "\"Condition\": {\"" + operator + "\": {\"" + key + "\": \"" + value + "\"}}}";
    }

    private String activation(String certificate, String status) {
        return resource("AWS::ACMPCA::CertificateAuthorityActivation", "\"CertificateAuthorityArn\": \"" + authority
                + "\", \"Certificate\": \"" + escaped(certificate) + "\", \"Status\": \"" + status + "\"");
    }

    private static String escaped(String pem) {
        return pem.replace("\r", "").replace("\n", "\\n");
    }

    private String status() {
        return pca.describeCertificateAuthority(request -> request.certificateAuthorityArn(authority))
                .certificateAuthority().statusAsString();
    }
}
