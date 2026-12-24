package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::ACMPCA::Certificate} and {@code AWS::ACMPCA::CertificateAuthorityActivation} in the form of AWS's guide: a
 * root that signs itself, and an issuer that the root signs, both in one stack.
 */
@QuarkusTest
@Timeout(120)
class CloudFormationAcmPcaCertificateIntegrationTest {

    private static final String TEMPLATE = """
            {"Parameters": {"Years": {"Type": "Number", "Default": 10}},
             "Resources": {
               "Root": {"Type": "AWS::ACMPCA::CertificateAuthority", "Properties": {
                 "Type": "ROOT", "KeyAlgorithm": "RSA_2048", "SigningAlgorithm": "SHA256WITHRSA",
                 "Subject": {"Organization": "Example Org", "CommonName": "Example Root"}}},
               "RootCertificate": {"Type": "AWS::ACMPCA::Certificate", "Properties": {
                 "CertificateAuthorityArn": {"Ref": "Root"},
                 "CertificateSigningRequest": {"Fn::GetAtt": ["Root", "CertificateSigningRequest"]},
                 "SigningAlgorithm": "SHA256WITHRSA",
                 "TemplateArn": "arn:aws:acm-pca:::template/RootCACertificate/V1",
                 "Validity": {"Type": "YEARS", "Value": 20}}},
               "RootActivation": {"Type": "AWS::ACMPCA::CertificateAuthorityActivation", "Properties": {
                 "CertificateAuthorityArn": {"Ref": "Root"},
                 "Certificate": {"Fn::GetAtt": ["RootCertificate", "Certificate"]}}},
               "Issuer": {"Type": "AWS::ACMPCA::CertificateAuthority", "Properties": {
                 "Type": "SUBORDINATE", "KeyAlgorithm": "RSA_2048", "SigningAlgorithm": "SHA256WITHRSA",
                 "Subject": {"Organization": "Example Org", "CommonName": "Example Issuer"}}},
               "IssuerCertificate": {"Type": "AWS::ACMPCA::Certificate", "Properties": {
                 "CertificateAuthorityArn": {"Ref": "RootActivation"},
                 "CertificateSigningRequest": {"Fn::GetAtt": ["Issuer", "CertificateSigningRequest"]},
                 "SigningAlgorithm": "SHA256WITHRSA",
                 "TemplateArn": "arn:aws:acm-pca:::template/SubordinateCACertificate_PathLen0/V1",
                 "Validity": {"Type": "YEARS", "Value": {"Ref": "Years"}}}}
               %s},
             "Outputs": {
               "Root": {"Value": {"Ref": "Root"}}, "Issuer": {"Value": {"Ref": "Issuer"}},
               "RootActivation": {"Value": {"Ref": "RootActivation"}},
               "CertificateRef": {"Value": {"Ref": "IssuerCertificate"}},
               "CertificateArn": {"Value": {"Fn::GetAtt": ["IssuerCertificate", "Arn"]}},
               "Certificate": {"Value": {"Fn::GetAtt": ["IssuerCertificate", "Certificate"]}},
               "RootChain": {"Value": {"Fn::GetAtt": ["RootActivation", "CompleteCertificateChain"]}}}}
            """;
    private static final String BROKEN = """
            , "Broken": {"Type": "AWS::SecretsManager::Secret", "DependsOn": "IssuerActivation", "Properties": {
              "SecretString": "explicit", "GenerateSecretString": {"PasswordLength": 32}}}""";

    private final String account = Long.toString(830_000_000_000L + Integer.toUnsignedLong(UUID.randomUUID().hashCode()));
    private final String stack = "pca-chain-" + UUID.randomUUID().toString().substring(0, 8);
    private final CloudFormationClient cfn =
            AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
    private final AcmPcaClient pca = AwsTestClients.create(AcmPcaClient.builder(), account, Region.US_EAST_1);

    @AfterEach
    void close() {
        cfn.close();
        pca.close();
    }

    @Test
    void aStackMakesARootAndTheIssuerThatItSigns() throws Exception {
        Map<String, String> outputs = outputs(create(activation("")));

        String root = outputs.get("Root");
        String issuer = outputs.get("Issuer");
        assertEquals(root, outputs.get("RootActivation"));
        assertEquals("ACTIVE", status(root));
        assertEquals("ACTIVE", status(issuer));
        String certificateArn = outputs.get("CertificateArn");
        assertTrue(certificateArn.startsWith(root + "/certificate/"), certificateArn);
        assertEquals(certificateArn + "|" + root, outputs.get("CertificateRef"));
        assertEquals(outputs.get("Certificate"), pca.getCertificate(request -> request.certificateAuthorityArn(root)
                .certificateArn(certificateArn)).certificate());
        assertEquals(pca.getCertificateAuthorityCertificate(request -> request.certificateAuthorityArn(root)).certificate(),
                outputs.get("RootChain"), "a root's complete chain is its certificate");
        GetCertificateAuthorityCertificateResponse held =
                pca.getCertificateAuthorityCertificate(request -> request.certificateAuthorityArn(issuer));
        List<X509Certificate> chain = certificates(held.certificate() + held.certificateChain());
        assertEquals(certificates(outputs.get("Certificate") + outputs.get("RootChain")), chain);
        chain.get(0).verify(chain.get(1).getPublicKey());
        chain.get(1).verify(chain.get(1).getPublicKey());

        CfnStackWaits.deleteStack(cfn, stack);
        assertEquals("DELETED", status(issuer));
        assertEquals("DELETED", status(root));
    }

    @Test
    void anActivationTurnsItsAuthorityOnAndOff() {
        String issuer = outputs(create(activation(""))).get("Issuer");
        try {
            CfnStackWaits.updateStack(cfn, stack, template(activation("DISABLED")), "UPDATE_COMPLETE");
            assertEquals("DISABLED", status(issuer));
            CfnStackWaits.updateStack(cfn, stack, template(activation("ACTIVE") + BROKEN), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals("DISABLED", status(issuer), "the rollback turns it off again");
            CfnStackWaits.updateStack(cfn, stack, template(activation("")), "UPDATE_COMPLETE");
            assertEquals("ACTIVE", status(issuer), "without a status it is active");
            CfnStackWaits.updateStack(cfn, stack, template(""), "UPDATE_COMPLETE");
            assertEquals("DISABLED", status(issuer), "without its activation it is off");
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
    }

    // An authority keeps its first certificate in Floci; AWS takes a renewed one.
    @Test
    void anotherCertificateForAnActiveAuthorityIsRefusedAndTheOldOneStays() {
        String issuer = outputs(create(activation(""))).get("Issuer");
        try {
            String before = certificate(issuer);
            String renewed = template(activation("")).replace("\"Default\": 10", "\"Default\": 9");

            CfnStackWaits.updateStack(cfn, stack, renewed, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(before, certificate(issuer));
            assertEquals("ACTIVE", status(issuer));
            assertTrue(cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .anyMatch(event -> "IssuerActivation".equals(event.logicalResourceId())
                            && event.resourceStatusReason() != null
                            && event.resourceStatusReason().contains("Only initial activation")));
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
    }

    private static String activation(String status) {
        return """
                , "IssuerActivation": {"Type": "AWS::ACMPCA::CertificateAuthorityActivation", "Properties": {
                  %s "CertificateAuthorityArn": {"Ref": "Issuer"},
                  "Certificate": {"Fn::GetAtt": ["IssuerCertificate", "Certificate"]},
                  "CertificateChain": {"Fn::GetAtt": ["RootActivation", "CompleteCertificateChain"]}}}
                """.formatted(status.isEmpty() ? "" : "\"Status\": \"" + status + "\",");
    }

    private static String template(String resources) {
        return TEMPLATE.formatted(resources);
    }

    private Stack create(String resources) {
        return CfnStackWaits.createStack(cfn, stack, template(resources), "CREATE_COMPLETE");
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private String status(String authority) {
        return pca.describeCertificateAuthority(request -> request.certificateAuthorityArn(authority))
                .certificateAuthority().statusAsString();
    }

    private String certificate(String authority) {
        return pca.getCertificateAuthorityCertificate(request -> request.certificateAuthorityArn(authority)).certificate();
    }

    private static List<X509Certificate> certificates(String pem) throws Exception {
        return CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII))).stream()
                .map(X509Certificate.class::cast).toList();
    }
}
