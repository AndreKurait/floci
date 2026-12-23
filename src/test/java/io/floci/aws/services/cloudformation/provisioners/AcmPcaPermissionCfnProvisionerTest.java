package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::ACMPCA::Permission} over a real Private CA service and the dispatcher's replacement policy: the
 * resource's identity, the refusal of a change that keeps it, the replacement a changed source account makes, and
 * the cleanup and rollback of the displaced permission.
 */
class AcmPcaPermissionCfnProvisionerTest {

    private static final String TYPE = "AWS::ACMPCA::Permission";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AcmPcaService service = new AcmPcaService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), MAPPER);
    private final AcmPcaPermissionCfnProvisioner provisioner = new AcmPcaPermissionCfnProvisioner(service, null);
    private final String authority = createAuthority();

    @Test
    void aCreateGrantsThePermissionAndItsIdentityIsAuthorityPrincipalAndSourceAccount() {
        StackResource resource = resource(null);

        provisioner.provision(resource, props(ACCOUNT, "IssueCertificate", "GetCertificate"), standalone(null, null));

        String id = AcmPcaService.permissionId(authority, "acm.amazonaws.com", ACCOUNT);
        assertEquals(id, resource.getPhysicalId());
        assertEquals(id, authority + "|acm.amazonaws.com|" + ACCOUNT);
        assertTrue(resource.getAttributes().isEmpty(), "the resource reference documents no return value");
        JsonNode listed = permissions();
        assertEquals(1, listed.size());
        assertEquals("acm.amazonaws.com", listed.get(0).path("Principal").asString());
        assertEquals(ACCOUNT, listed.get(0).path("SourceAccount").asString());
        assertEquals("GetCertificate", listed.get(0).path("Actions").get(0).asString());
        assertEquals("IssueCertificate", listed.get(0).path("Actions").get(1).asString());
    }

    @Test
    void aCreateWithoutASourceAccountGrantsOneForEverySource() {
        StackResource resource = resource(null);

        provisioner.provision(resource, json("""
                {"CertificateAuthorityArn": "%s", "Principal": "acm.amazonaws.com", "Actions": ["IssueCertificate"]}
                """.formatted(authority)), standalone(null, null));

        assertEquals(authority + "|acm.amazonaws.com|", resource.getPhysicalId());
        assertFalse(permissions().get(0).has("SourceAccount"));
        provisioner.delete(TYPE, resource.getPhysicalId(), REGION);
        assertEquals(0, permissions().size());
    }

    @Test
    void anEmptySourceAccountIsRefusedInsteadOfGrantingOneForEverySource() {
        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource(null), json("""
                {"CertificateAuthorityArn": "%s", "Principal": "acm.amazonaws.com", "Actions": ["IssueCertificate"],
                 "SourceAccount": {"Fn::Join": ["", []]}}
                """.formatted(authority)), standalone(null, null)));

        assertEquals(TYPE + " SourceAccount must not be empty.", refused.getMessage());
        assertEquals(0, permissions().size());
    }

    @Test
    void aMissingAuthorityOrPrincipalIsAValidationErrorBeforeAnythingIsGranted() {
        AwsException noAuthority = assertThrows(AwsException.class, () -> provisioner.provision(resource(null),
                json("{\"Principal\": \"acm.amazonaws.com\", \"Actions\": [\"IssueCertificate\"]}"),
                standalone(null, null)));
        AwsException noPrincipal = assertThrows(AwsException.class, () -> provisioner.provision(resource(null),
                json("{\"CertificateAuthorityArn\": \"%s\", \"Actions\": [\"IssueCertificate\"]}".formatted(authority)),
                standalone(null, null)));

        assertEquals("ValidationError", noAuthority.getErrorCode());
        assertEquals("ValidationError", noPrincipal.getErrorCode());
        assertEquals(0, permissions().size());
    }

    @Test
    void anUpdateThatChangesNothingGrantsNothingAgain() {
        JsonNode props = props(ACCOUNT, "IssueCertificate", "GetCertificate");
        StackResource resource = resource(null);
        provisioner.provision(resource, props, standalone(null, null));
        String id = resource.getPhysicalId();
        long createdAt = permissions().get(0).path("CreatedAt").asLong();

        StackResource updated = resource(id);
        provisioner.provision(updated, props, standalone(id, props));

        assertEquals(id, updated.getPhysicalId());
        assertEquals(1, permissions().size());
        assertEquals(createdAt, permissions().get(0).path("CreatedAt").asLong());
        assertTrue(provisioner.rollbackUpdate(updated), "nothing to undo is a restored resource");
        assertFalse(provisioner.hasReplacementUpdate(updated));
    }

    @Test
    void aChangeThatKeepsTheIdentityGrantsAgainAndIsRefusedAsOnAws() {
        JsonNode before = props(ACCOUNT, "IssueCertificate", "GetCertificate", "ListPermissions");
        StackResource resource = resource(null);
        provisioner.provision(resource, before, standalone(null, null));
        String id = resource.getPhysicalId();

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource(id),
                props(ACCOUNT, "IssueCertificate"), standalone(id, before)));

        assertEquals("PermissionAlreadyExistsException", refused.getErrorCode());
        JsonNode listed = permissions();
        assertEquals(1, listed.size());
        assertEquals(3, listed.get(0).path("Actions").size(), "the permission keeps the actions it was granted");
    }

    @Test
    void aChangedSourceAccountReplacesThePermissionAndTheOldOneGoesWithTheCleanup() {
        JsonNode before = props(ACCOUNT, "IssueCertificate");
        StackResource previous = resource(null);
        provisioner.provision(previous, before, standalone(null, null));
        String oldId = previous.getPhysicalId();

        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, previous,
                props(OTHER_ACCOUNT, "IssueCertificate"), standalone(oldId, before));

        String newId = AcmPcaService.permissionId(authority, "acm.amazonaws.com", OTHER_ACCOUNT);
        assertEquals(newId, replaced.getPhysicalId());
        assertEquals(2, permissions().size(), "the displaced permission stays until the update commits");
        assertTrue(provisioner.hasReplacementUpdate(replaced));
        assertEquals(oldId, provisioner.updateCleanupPhysicalId(replaced));

        UpdateCleanupResult cleaned = provisioner.completeUpdate(replaced);

        assertTrue(cleaned.applicable());
        assertTrue(cleaned.complete());
        JsonNode listed = permissions();
        assertEquals(1, listed.size());
        assertEquals(OTHER_ACCOUNT, listed.get(0).path("SourceAccount").asString());
    }

    @Test
    void aRollbackDeletesTheReplacementAndNamesThePriorPermissionAgain() {
        JsonNode before = props(ACCOUNT, "IssueCertificate");
        StackResource previous = resource(null);
        provisioner.provision(previous, before, standalone(null, null));
        String oldId = previous.getPhysicalId();
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, previous,
                props(OTHER_ACCOUNT, "IssueCertificate"), standalone(oldId, before));
        assertNotEquals(oldId, replaced.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(replaced));

        assertEquals(oldId, replaced.getPhysicalId());
        JsonNode listed = permissions();
        assertEquals(1, listed.size());
        assertEquals(ACCOUNT, listed.get(0).path("SourceAccount").asString());
    }

    @Test
    void aDeleteOfAPermissionAlreadyGoneOrOfAnIdItDoesNotKnowChangesNothing() {
        StackResource resource = resource(null);
        provisioner.provision(resource, props(ACCOUNT, "IssueCertificate"), standalone(null, null));

        provisioner.delete(TYPE, "not-a-permission-id", REGION);
        assertEquals(1, permissions().size());
        provisioner.delete(TYPE, resource.getPhysicalId(), REGION);
        assertEquals(0, permissions().size());
        provisioner.delete(TYPE, resource.getPhysicalId(), REGION);
        // The authority itself is gone: the permission went with it.
        provisioner.delete(TYPE, AcmPcaService.permissionId(authority.substring(0, authority.lastIndexOf('/') + 1)
                + "00000000-0000-0000-0000-000000000000", "acm.amazonaws.com", null), REGION);
    }

    private JsonNode permissions() {
        ObjectNode request = MAPPER.createObjectNode().put("CertificateAuthorityArn", authority);
        return service.listPermissions(request, REGION).path("Permissions");
    }

    private JsonNode props(String source, String... actions) {
        ObjectNode props = MAPPER.createObjectNode().put("CertificateAuthorityArn", authority)
                .put("Principal", "acm.amazonaws.com").put("SourceAccount", source);
        ArrayNode list = props.putArray("Actions");
        for (String action : actions) {
            list.add(action);
        }
        return props;
    }

    private static StackResource resource(String physicalId) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Grant");
        resource.setResourceType(TYPE);
        resource.setPhysicalId(physicalId);
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    private String createAuthority() {
        ObjectNode request = MAPPER.createObjectNode().put("CertificateAuthorityType", "ROOT");
        request.putObject("CertificateAuthorityConfiguration").put("KeyAlgorithm", "RSA_2048")
                .put("SigningAlgorithm", "SHA256WITHRSA").putObject("Subject").put("CommonName", "permission-test");
        return service.create(request, REGION).path("CertificateAuthorityArn").asString();
    }
}
