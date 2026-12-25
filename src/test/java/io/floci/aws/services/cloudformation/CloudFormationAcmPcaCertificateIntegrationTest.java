package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.GetCertificateAuthorityCertificateResponse;
import software.amazon.awssdk.services.acmpca.model.Tag;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInRelativeOrder;
import static org.hamcrest.Matchers.endsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A root and an issuing authority that a stack makes, signs and activates. */
@QuarkusTest
class CloudFormationAcmPcaCertificateIntegrationTest {

    private static final String ACCOUNT = "471200000005";

    private final String rootId = UUID.randomUUID().toString();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-pca-certificates");

    @Test
    void aStackActivatesAHierarchyAndReissuesItsRoot() {
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1);
             AcmPcaClient pca = AwsTestClients.create(AcmPcaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            Stack created = CfnStackWaits.createStack(stacks, stack.name(), template(10, "ACTIVE", ""),
                    "CREATE_COMPLETE");
            String root = output(created, "Root");
            String issuing = output(created, "Issuing");
            assertThat(root, endsWith(":certificate-authority/" + rootId));
            assertEquals("ACTIVE", status(pca, root));
            assertEquals("ACTIVE", status(pca, issuing));
            String first = installed(pca, root).certificate();
            assertEquals(first.strip(), output(created, "RootCertificate").strip());
            assertEquals(first.strip(), output(created, "RootChain"));
            assertEquals(first.strip(), installed(pca, issuing).certificateChain().strip());
            assertEquals(root + "/certificate/", output(created, "RootCertificateArn").replaceFirst("[^/]*$", ""));

            CfnStackWaits.updateStack(stacks, stack.name(), template(20, "DISABLED", failingResourceAfter("Activated")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(first, installed(pca, root).certificate());
            assertEquals(first.strip(), installed(pca, issuing).certificateChain().strip());
            assertEquals("ACTIVE", status(pca, issuing));

            Stack reissued = CfnStackWaits.updateStack(stacks, stack.name(), template(20, "DISABLED", ""),
                    "UPDATE_COMPLETE");
            assertEquals(root, output(reissued, "Root"));
            String second = installed(pca, root).certificate();
            assertNotEquals(first, second);
            assertEquals(second.strip(), installed(pca, issuing).certificateChain().strip());
            assertEquals("ACTIVE", status(pca, root));
            assertEquals("DISABLED", status(pca, issuing));

            CfnStackWaits.deleteStack(stacks, stack.name());
            assertEquals("DELETED", status(pca, root));
            assertEquals("DELETED", status(pca, issuing));
        }
    }

    @Test
    void anAuthorityKeepsItsIdAndGoesAfterItsActivation() {
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1);
             AcmPcaClient pca = AwsTestClients.create(AcmPcaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String complete = template(10, "ACTIVE", "");
            Stack created = CfnStackWaits.createStack(stacks, stack.name(), complete, "CREATE_COMPLETE");
            String root = output(created, "Root");
            String issuing = output(created, "Issuing");

            CfnStackWaits.updateStack(stacks, stack.name(), complete.replace(rootId, UUID.randomUUID().toString())
                    .replace("\"pki\"", "\"other\""), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Map.of("team", "pki"), tags(pca, root));
            CfnStackWaits.updateStack(stacks, stack.name(), complete.replace("\"pki\"", "\"platform\""),
                    "UPDATE_COMPLETE");
            assertEquals(Map.of("team", "platform"), tags(pca, root));

            CfnStackWaits.updateStack(stacks, stack.name(), rootOnly(complete), "UPDATE_COMPLETE");
            assertEquals("ACTIVE", status(pca, root));
            assertEquals("DELETED", status(pca, issuing));
            List<String> deleted = stacks.describeStackEvents(request -> request.stackName(stack.name()))
                    .stackEvents().stream()
                    .filter(event -> event.resourceStatus() == ResourceStatus.DELETE_COMPLETE)
                    .map(StackEvent::logicalResourceId).toList().reversed();
            assertThat(deleted, containsInRelativeOrder("Activated", "Issuing"));
            CfnStackWaits.deleteStack(stacks, stack.name());
        }
    }

    /** The template without its issuing authority. */
    private static String rootOnly(String template) {
        ObjectNode parsed = (ObjectNode) JacksonConfig.jsonMapper().readTree(template);
        ((ObjectNode) parsed.get("Resources")).remove(List.of("Issuing", "IssuingCertificate", "Activated"));
        ((ObjectNode) parsed.get("Outputs")).remove("Issuing");
        return parsed.toString();
    }

    private static Map<String, String> tags(AcmPcaClient pca, String authority) {
        return pca.listTags(request -> request.certificateAuthorityArn(authority)).tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static GetCertificateAuthorityCertificateResponse installed(AcmPcaClient pca, String authority) {
        return pca.getCertificateAuthorityCertificate(request -> request.certificateAuthorityArn(authority));
    }

    private static String status(AcmPcaClient pca, String authority) {
        return pca.describeCertificateAuthority(request -> request.certificateAuthorityArn(authority))
                .certificateAuthority().statusAsString();
    }

    private String template(int years, String issuingStatus, String more) {
        return """
                {"Resources": {
                  "Root": {"Type": "AWS::ACMPCA::CertificateAuthority", "Properties": {"Type": "ROOT",
                    "KeyAlgorithm": "RSA_2048", "SigningAlgorithm": "SHA256WITHRSA",
                    "Subject": {"CommonName": "Example Root"},
                    "Tags": [{"Key": "floci:override-id", "Value": "%s"}, {"Key": "team", "Value": "pki"}]}},
                  "RootCertificate": {"Type": "AWS::ACMPCA::Certificate", "Properties": {
                    "CertificateAuthorityArn": {"Ref": "Root"},
                    "CertificateSigningRequest": {"Fn::GetAtt": ["Root", "CertificateSigningRequest"]},
                    "SigningAlgorithm": "SHA256WITHRSA",
                    "TemplateArn": "arn:aws:acm-pca:::template/RootCACertificate/V1",
                    "Validity": {"Type": "YEARS", "Value": %d}}},
                  "RootActivation": {"Type": "AWS::ACMPCA::CertificateAuthorityActivation", "Properties": {
                    "CertificateAuthorityArn": {"Ref": "Root"},
                    "Certificate": {"Fn::GetAtt": ["RootCertificate", "Certificate"]}, "Status": "ACTIVE"}},
                  "Issuing": {"Type": "AWS::ACMPCA::CertificateAuthority", "Properties": {"Type": "SUBORDINATE",
                    "KeyAlgorithm": "RSA_2048", "SigningAlgorithm": "SHA256WITHRSA",
                    "Subject": {"CommonName": "Example Issuing"}}},
                  "IssuingCertificate": {"Type": "AWS::ACMPCA::Certificate", "DependsOn": "RootActivation",
                    "Properties": {"CertificateAuthorityArn": {"Ref": "Root"},
                    "CertificateSigningRequest": {"Fn::GetAtt": ["Issuing", "CertificateSigningRequest"]},
                    "SigningAlgorithm": "SHA256WITHRSA",
                    "TemplateArn": "arn:aws:acm-pca:::template/SubordinateCACertificate_PathLen0/V1",
                    "Validity": {"Type": "DAYS", "Value": 900}}},
                  "Activated": {"Type": "AWS::ACMPCA::CertificateAuthorityActivation", "Properties": {
                    "CertificateAuthorityArn": {"Ref": "Issuing"},
                    "Certificate": {"Fn::GetAtt": ["IssuingCertificate", "Certificate"]},
                    "CertificateChain": {"Fn::GetAtt": ["RootActivation", "CompleteCertificateChain"]},
                    "Status": "%s"}}%s},
                 "Outputs": {"Root": {"Value": {"Ref": "RootActivation"}}, "Issuing": {"Value": {"Ref": "Issuing"}},
                  "RootCertificate": {"Value": {"Fn::GetAtt": ["RootCertificate", "Certificate"]}},
                  "RootCertificateArn": {"Value": {"Fn::GetAtt": ["RootCertificate", "Arn"]}},
                  "RootChain": {"Value": {"Fn::GetAtt": ["RootActivation", "CompleteCertificateChain"]}}}}
                """.formatted(rootId, years, issuingStatus, more);
    }
}
