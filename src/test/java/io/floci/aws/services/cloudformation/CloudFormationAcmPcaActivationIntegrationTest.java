package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.GetCertificateAuthorityCertificateResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A root and a subordinate authority that one template takes to {@code ACTIVE}, with
 * {@code AWS::ACMPCA::Certificate} and {@code AWS::ACMPCA::CertificateAuthorityActivation}, as the Private CA user
 * guide writes it; observed with the Private CA API.
 */
@QuarkusTest
@Timeout(120)
class CloudFormationAcmPcaActivationIntegrationTest {

    @Test
    void oneTemplateActivatesARootAndASubordinateAuthority() throws Exception {
        String account = Long.toString(860_000_000_000L + Integer.toUnsignedLong(UUID.randomUUID().hashCode()));
        String stack = "pca-activation-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
                AcmPcaClient pca = AwsTestClients.create(AcmPcaClient.builder(), account, Region.US_EAST_1)) {
            Map<String, String> outputs = outputs(CfnStackWaits.createStack(cfn, stack, template("ACTIVE", ""),
                    "CREATE_COMPLETE"));
            String root = outputs.get("Root");
            String issuing = outputs.get("Issuing");
            assertEquals("ACTIVE", status(pca, root));
            assertEquals("ACTIVE", status(pca, issuing));
            assertEquals(root, outputs.get("RootActivation"), "Ref is the authority's ARN");
            assertEquals(outputs.get("CertificateArn") + "|" + root, outputs.get("CertificateRef"));

            GetCertificateAuthorityCertificateResponse installed = pca.getCertificateAuthorityCertificate(
                    request -> request.certificateAuthorityArn(issuing));
            assertEquals(outputs.get("Certificate"), installed.certificate());
            assertEquals(outputs.get("CompleteChain"), installed.certificate() + installed.certificateChain());
            X509Certificate certificate = parse(installed.certificate());
            X509Certificate issuer = parse(installed.certificateChain());
            certificate.verify(issuer.getPublicKey());
            assertEquals("CN=Example Issuing CA", certificate.getSubjectX500Principal().getName());
            assertEquals(issuer.getSubjectX500Principal(), certificate.getIssuerX500Principal());

            // Status changes in place, and an update that fails later puts it back.
            CfnStackWaits.updateStack(cfn, stack, template("DISABLED", """
                    ,"Fails":{"Type":"AWS::ACMPCA::CertificateAuthorityActivation","DependsOn":"IssuingActivation",
                      "Properties":{"CertificateAuthorityArn":{"Ref":"Root"},"Certificate":"none"}}"""),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("ACTIVE", status(pca, issuing));
            CfnStackWaits.updateStack(cfn, stack, template("DISABLED", ""), "UPDATE_COMPLETE");
            assertEquals("DISABLED", status(pca, issuing));
            assertEquals(installed.certificate(), pca.getCertificateAuthorityCertificate(
                    request -> request.certificateAuthorityArn(issuing)).certificate());

            CfnStackWaits.deleteStack(cfn, stack);
            assertEquals("DELETED", status(pca, issuing));
            assertEquals("DELETED", status(pca, root));
        }
    }

    private static String status(AcmPcaClient pca, String authority) {
        return pca.describeCertificateAuthority(request -> request.certificateAuthorityArn(authority))
                .certificateAuthority().statusAsString();
    }

    private static X509Certificate parse(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)));
    }

    private static Map<String, String> outputs(Stack stack) {
        assertTrue(stack.hasOutputs());
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static String template(String status, String extra) {
        return """
                {
                  "Parameters":{"Years":{"Type":"Number","Default":"10"}},
                  "Resources":{
                    "Root":{"Type":"AWS::ACMPCA::CertificateAuthority","Properties":{
                      "Type":"ROOT","KeyAlgorithm":"RSA_2048","SigningAlgorithm":"SHA256WITHRSA",
                      "Subject":{"CommonName":"Example Root CA"}}},
                    "RootCertificate":{"Type":"AWS::ACMPCA::Certificate","Properties":{
                      "CertificateAuthorityArn":{"Ref":"Root"},
                      "CertificateSigningRequest":{"Fn::GetAtt":["Root","CertificateSigningRequest"]},
                      "SigningAlgorithm":"SHA256WITHRSA",
                      "TemplateArn":{"Fn::Sub":"arn:${AWS::Partition}:acm-pca:::template/RootCACertificate/V1"},
                      "Validity":{"Type":"YEARS","Value":20}}},
                    "RootActivation":{"Type":"AWS::ACMPCA::CertificateAuthorityActivation","Properties":{
                      "CertificateAuthorityArn":{"Ref":"Root"},
                      "Certificate":{"Fn::GetAtt":["RootCertificate","Certificate"]}}},
                    "Issuing":{"Type":"AWS::ACMPCA::CertificateAuthority","Properties":{
                      "Type":"SUBORDINATE","KeyAlgorithm":"RSA_2048","SigningAlgorithm":"SHA256WITHRSA",
                      "Subject":{"CommonName":"Example Issuing CA"}}},
                    "IssuingCertificate":{"Type":"AWS::ACMPCA::Certificate","Properties":{
                      "CertificateAuthorityArn":{"Ref":"RootActivation"},
                      "CertificateSigningRequest":{"Fn::GetAtt":["Issuing","CertificateSigningRequest"]},
                      "SigningAlgorithm":"SHA256WITHRSA",
                      "TemplateArn":{"Fn::Sub":
                        "arn:${AWS::Partition}:acm-pca:::template/SubordinateCACertificate_PathLen0/V1"},
                      "Validity":{"Type":"YEARS","Value":{"Ref":"Years"}}}},
                    "IssuingActivation":{"Type":"AWS::ACMPCA::CertificateAuthorityActivation","Properties":{
                      "CertificateAuthorityArn":{"Ref":"Issuing"},
                      "Certificate":{"Fn::GetAtt":["IssuingCertificate","Certificate"]},
                      "CertificateChain":{"Fn::GetAtt":["RootActivation","CompleteCertificateChain"]},
                      "Status":"%s"}}%s
                  },
                  "Outputs":{
                    "Root":{"Value":{"Ref":"Root"}},
                    "RootActivation":{"Value":{"Ref":"RootActivation"}},
                    "Issuing":{"Value":{"Ref":"Issuing"}},
                    "Certificate":{"Value":{"Fn::GetAtt":["IssuingCertificate","Certificate"]}},
                    "CertificateArn":{"Value":{"Fn::GetAtt":["IssuingCertificate","Arn"]}},
                    "CertificateRef":{"Value":{"Ref":"IssuingCertificate"}},
                    "CompleteChain":{"Value":{"Fn::GetAtt":["IssuingActivation","CompleteCertificateChain"]}}
                  }
                }
                """.formatted(status, extra);
    }
}
