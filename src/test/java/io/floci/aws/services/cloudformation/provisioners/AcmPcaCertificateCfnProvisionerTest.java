package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::ACMPCA::Certificate} and {@code AWS::ACMPCA::CertificateAuthorityActivation} over a real Private CA
 * service: what they issue and install, what an update keeps, replaces or refuses, and what a delete leaves.
 */
class AcmPcaCertificateCfnProvisionerTest {

    private static final String CERTIFICATE = "AWS::ACMPCA::Certificate";
    private static final String ACTIVATION = "AWS::ACMPCA::CertificateAuthorityActivation";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROOT = "RootCACertificate/V1";
    private static final String SUBORDINATE = "SubordinateCACertificate_PathLen0/V1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AcmPcaService service = new AcmPcaService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), MAPPER);
    private final AcmPcaCertificateCfnProvisioner provisioner = new AcmPcaCertificateCfnProvisioner(service, null);
    private final String root = authority("ROOT", "root");

    @Test
    void aCertificateIsIssuedAndNamedByItsArnAndItsAuthority() {
        StackResource resource = issue(root, root, ROOT);

        String arn = resource.getAttributes().get("Arn");
        assertTrue(arn.startsWith(root + "/certificate/"), arn);
        assertEquals(arn + "|" + root, resource.getPhysicalId());
        assertEquals(Set.of("Arn", "Certificate"), resource.getAttributes().keySet());
        assertEquals(certificate(root, arn), resource.getAttributes().get("Certificate"));
        assertEquals("PENDING_CERTIFICATE", status(root), "issuing installs nothing");
    }

    @Test
    void thePeriodTakesItsNumberAsTextAndAStartOfItsOwn() {
        ObjectNode props = certificateProps(root, root, ROOT);
        props.putObject("Validity").put("Type", "ABSOLUTE").put("Value", "4102444800");
        props.putObject("ValidityNotBefore").put("Type", "ABSOLUTE").put("Value", 1_700_000_000);

        StackResource activation = activate(root, provision(CERTIFICATE, props).getAttributes().get("Certificate"), null, null);

        assertEquals(root, activation.getPhysicalId());
        JsonNode described = describe(root);
        assertEquals(1_700_000_000L, described.path("NotBefore").asLong());
        assertEquals(4_102_444_800L, described.path("NotAfter").asLong());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CertificateAuthorityArn", "CertificateSigningRequest", "SigningAlgorithm", "Validity"})
    void aCertificateWithoutARequiredPropertyIsAValidationError(String name) {
        ObjectNode props = certificateProps(root, root, ROOT);
        props.remove(name);

        AwsException refused = assertThrows(AwsException.class, () -> provision(CERTIFICATE, props));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(CERTIFICATE + " requires " + name, refused.getMessage());
    }

    @Test
    void anUpdateIssuesAnotherCertificateOnlyWhenAPropertyChanged() {
        JsonNode props = certificateProps(root, root, ROOT);
        StackResource issued = provision(CERTIFICATE, props);
        String first = issued.getAttributes().get("Arn");

        StackResource kept = resource(CERTIFICATE, issued.getPhysicalId(), issued.getAttributes());
        provisioner.provision(kept, props, standalone(issued.getPhysicalId(), props));
        assertEquals(first, kept.getAttributes().get("Arn"));

        ObjectNode longer = certificateProps(root, root, ROOT);
        longer.putObject("Validity").put("Type", "DAYS").put("Value", 30);
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, issued, longer,
                standalone(issued.getPhysicalId(), props));
        assertNotEquals(first, replaced.getAttributes().get("Arn"));
        assertTrue(provisioner.hasReplacementUpdate(replaced));
        assertTrue(provisioner.completeUpdate(replaced).complete());
        assertFalse(certificate(root, first).isBlank(), "nothing revokes the certificate that was replaced");
    }

    @Test
    void aTemplateTakesARootAndASubordinateAuthorityToActive() {
        String rootCertificate = issue(root, root, ROOT).getAttributes().get("Certificate");
        StackResource rootActivation = activate(root, rootCertificate, null, null);
        assertEquals("ACTIVE", status(root));
        assertEquals(root, rootActivation.getPhysicalId(), "Ref is the authority's ARN");
        assertEquals(Map.of("CompleteCertificateChain", rootCertificate), rootActivation.getAttributes());

        String issuing = authority("SUBORDINATE", "issuing");
        String certificate = issue(root, issuing, SUBORDINATE).getAttributes().get("Certificate");
        StackResource activation = activate(issuing, certificate,
                rootActivation.getAttributes().get("CompleteCertificateChain"), null);

        assertEquals("ACTIVE", status(issuing));
        assertEquals(certificate + rootCertificate, activation.getAttributes().get("CompleteCertificateChain"));
        JsonNode installed = service.caCertificate(request(issuing), REGION);
        assertEquals(certificate, installed.path("Certificate").asString());
        assertEquals(rootCertificate, installed.path("CertificateChain").asString());
    }

    @Test
    void theStatusUpdatesInPlaceAndTheCertificateIsInstalledOnce() {
        String certificate = issue(root, root, ROOT).getAttributes().get("Certificate");
        StackResource activation = activate(root, certificate, null, "DISABLED");
        assertEquals("DISABLED", status(root));

        JsonNode before = activationProps(root, certificate, null, "DISABLED");
        // The same certificate, though its lines end in another way.
        JsonNode after = activationProps(root, certificate.replace("\n", "\r\n"), null, null);
        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, activation, after,
                standalone(root, before));

        assertEquals("ACTIVE", status(root), "Status defaults to ACTIVE");
        assertFalse(provisioner.hasReplacementUpdate(updated));
        ProvisionContexts.provisionUpdate(provisioner, updated, before, standalone(root, after));
        assertEquals("DISABLED", status(root), "the previous template's properties restore it");
    }

    @Test
    void anotherCertificateForAnActiveAuthorityIsRefusedByTheServiceAndTheOldOneStays() {
        String certificate = issue(root, root, ROOT).getAttributes().get("Certificate");
        String other = issue(root, root, ROOT).getAttributes().get("Certificate");
        StackResource activation = activate(root, certificate, null, null);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(
                resource(ACTIVATION, root, activation.getAttributes()), activationProps(root, other, null, null),
                standalone(root, activationProps(root, certificate, null, null))));

        assertEquals("InvalidStateException", refused.getErrorCode());
        assertEquals(certificate, service.caCertificate(request(root), REGION).path("Certificate").asString());
    }

    @Test
    void anUnknownStatusOrAMissingCertificateIsRefusedBeforeAnythingIsInstalled() {
        String certificate = issue(root, root, ROOT).getAttributes().get("Certificate");

        AwsException status = assertThrows(AwsException.class, () -> activate(root, certificate, null, "EXPIRED"));
        AwsException missing = assertThrows(AwsException.class, () -> activate(root, "", null, null));

        assertEquals(ACTIVATION + " Status must be ACTIVE or DISABLED", status.getMessage());
        assertEquals(ACTIVATION + " requires Certificate", missing.getMessage());
        assertEquals("PENDING_CERTIFICATE", status(root));
    }

    @Test
    void anotherAuthorityReplacesTheActivationAndTheCleanupDisablesTheFirst() {
        String certificate = issue(root, root, ROOT).getAttributes().get("Certificate");
        StackResource activation = activate(root, certificate, null, null);
        String next = authority("ROOT", "next");
        JsonNode props = activationProps(next, issue(next, next, ROOT).getAttributes().get("Certificate"), null, null);

        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, activation, props,
                standalone(root, activationProps(root, certificate, null, null)));
        assertEquals(next, replaced.getPhysicalId());
        assertEquals("ACTIVE", status(root), "the first authority works until the update commits");
        assertTrue(provisioner.completeUpdate(replaced).complete());

        assertEquals("DISABLED", status(root));
        assertEquals("ACTIVE", status(next));
    }

    @Test
    void aDeleteDisablesTheAuthorityAndRevokesNothing() {
        StackResource issued = issue(root, root, ROOT);
        activate(root, issued.getAttributes().get("Certificate"), null, null);

        provisioner.delete(CERTIFICATE, issued.getPhysicalId(), REGION);
        assertEquals("ACTIVE", status(root));
        provisioner.delete(ACTIVATION, root, REGION);
        assertEquals("DISABLED", status(root));
        provisioner.delete(ACTIVATION, root, REGION);
        assertFalse(certificate(root, issued.getAttributes().get("Arn")).isBlank());

        service.delete(request(root), REGION);
        provisioner.delete(ACTIVATION, root, REGION);
        provisioner.delete(ACTIVATION, root.replaceAll("[0-9a-f-]{36}$", "00000000-0000-0000-0000-000000000000"), REGION);
        assertEquals("DELETED", status(root));
    }

    private StackResource issue(String issuer, String subject, String template) {
        return provision(CERTIFICATE, certificateProps(issuer, subject, template));
    }

    private StackResource activate(String authority, String certificate, String chain, String status) {
        return provision(ACTIVATION, activationProps(authority, certificate, chain, status));
    }

    private StackResource provision(String type, JsonNode props) {
        StackResource resource = resource(type, null, Map.of());
        provisioner.provision(resource, props, standalone(null, null));
        return resource;
    }

    private ObjectNode certificateProps(String issuer, String subject, String template) {
        ObjectNode props = MAPPER.createObjectNode().put("CertificateAuthorityArn", issuer)
                .put("CertificateSigningRequest", service.csr(request(subject), REGION).path("Csr").asString())
                .put("SigningAlgorithm", "SHA256WITHRSA").put("TemplateArn", "arn:aws:acm-pca:::template/" + template);
        props.putObject("Validity").put("Type", "DAYS").put("Value", ROOT.equals(template) ? 20 : 10);
        return props;
    }

    private static ObjectNode activationProps(String authority, String certificate, String chain, String status) {
        ObjectNode props = MAPPER.createObjectNode().put("CertificateAuthorityArn", authority)
                .put("Certificate", certificate);
        if (chain != null) {
            props.put("CertificateChain", chain);
        }
        if (status != null) {
            props.put("Status", status);
        }
        return props;
    }

    private String authority(String type, String name) {
        ObjectNode request = MAPPER.createObjectNode().put("CertificateAuthorityType", type);
        request.putObject("CertificateAuthorityConfiguration").put("KeyAlgorithm", "RSA_2048")
                .put("SigningAlgorithm", "SHA256WITHRSA").putObject("Subject").put("CommonName", name);
        return service.create(request, REGION).path("CertificateAuthorityArn").asString();
    }

    private JsonNode describe(String authority) {
        return service.describe(request(authority), REGION).path("CertificateAuthority");
    }

    private String status(String authority) {
        return describe(authority).path("Status").asString();
    }

    private String certificate(String authority, String arn) {
        return service.certificate(request(authority).put("CertificateArn", arn), REGION).path("Certificate").asString();
    }

    private static ObjectNode request(String authority) {
        return MAPPER.createObjectNode().put("CertificateAuthorityArn", authority);
    }

    private static StackResource resource(String type, String physicalId, Map<String, String> attributes) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Resource");
        resource.setResourceType(type);
        resource.setPhysicalId(physicalId);
        resource.setAttributes(new HashMap<>(attributes));
        return resource;
    }
}
