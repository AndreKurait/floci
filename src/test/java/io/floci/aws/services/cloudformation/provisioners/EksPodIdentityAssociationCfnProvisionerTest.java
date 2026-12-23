package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksPodIdentityAssociationService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.eks.model.UpdatePodIdentityAssociationRequest;
import io.floci.aws.services.eks.model.WorkloadIdentityConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksPodIdentityAssociationCfnProvisionerTest {

    private static final String TYPE = "AWS::EKS::PodIdentityAssociation";
    private static final String ID = "c|a-1";
    private static final PodIdentityAssociation LIVE = new PodIdentityAssociation("c", "apps", "web", "arn:role",
            "arn:a-1", "a-1", Map.of(), 1, 1, null, null, null, "external", null, null);

    private final EksService eks = mock(EksService.class);
    private final EksPodIdentityAssociationService associations = mock(EksPodIdentityAssociationService.class);
    private final EksPodIdentityAssociationCfnProvisioner provisioner =
            new EksPodIdentityAssociationCfnProvisioner(eks, associations);
    private final Cluster cluster = new Cluster();
    private final StackResource resource = ProvisionContexts.resource(TYPE, "Association");

    @BeforeEach
    void setUp() {
        cluster.setName("c");
        cluster.setStatus(ClusterStatus.ACTIVE);
        when(eks.describeCluster("c")).thenReturn(cluster);
        when(associations.find(cluster, "a-1")).thenReturn(Optional.of(LIVE));
        when(associations.describe(cluster, "a-1")).thenReturn(LIVE);
        resource.setPhysicalId(ID);
    }

    @Test
    void aNewAssociationIsReferredToByItsId() {
        // Catches: Ref giving a template something other than the ID EKS's operations take.
        when(associations.create(any(), any())).thenReturn(LIVE);
        provisioner.provision(resource, template("arn:role", ""), standalone(null, null));

        assertEquals("a-1", provisioner.referenceValue(resource.getPhysicalId()));
        assertEquals("a-1", provisioner.publicPhysicalId(resource.getPhysicalId()));
        assertEquals(Map.of("AssociationArn", "arn:a-1", "AssociationId", "a-1", "ExternalId", "external",
                EksMemberProvisioner.TAG_KEYS_ATTR, "[]"), resource.getAttributes());
    }

    @Test
    void anUpdateSendsWhatTheTemplateChangedAndARollbackPutsItBack() {
        // Catches: an association left with the policy of an update that was rolled back.
        provisioner.provision(resource, template("arn:other", ", \"Policy\": \"{}\""),
                standalone(ID, template("arn:role", ", \"DisableSessionTags\": true")));

        verify(associations).update(cluster, "a-1",
                new UpdatePodIdentityAssociationRequest("arn:other", null, null, null, "{}"));
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(associations).restore(cluster, LIVE);
    }

    @Test
    void anUpdateThatOnlyDropsAPropertyLeavesTheAssociation() {
        // Catches: a template's update refused because UpdatePodIdentityAssociation needs something to change.
        provisioner.provision(resource, template("arn:role", ""),
                standalone(ID, template("arn:role", ", \"Policy\": \"{}\"")));

        verify(associations, never()).update(any(), anyString(), any());
        assertEquals(ID, resource.getPhysicalId());
    }

    @Test
    void enablingWorkloadIdentityClearsATargetRoleTheTemplateNoLongerHas() {
        // Catches: a stack that can't go from a target role to workload identity, which exclude each other.
        String template = "arn:aws:iam::123456789012:workload-identity-template/web";
        String provider = "arn:aws:iam::123456789012:workload-identity-provider/spiffe";
        String identity = "{\"Enabled\": %s, \"TemplateArn\": \"" + template + "\", \"ProviderArn\": \"" + provider
                + "\"}";
        when(associations.find(cluster, "a-1")).thenReturn(Optional.of(new PodIdentityAssociation("c", "apps", "web",
                "arn:role", "arn:a-1", "a-1", Map.of(), 1, 1, null, "arn:target", null, "external", null, null)));
        WorkloadIdentityConfig off = new WorkloadIdentityConfig(false, template, provider);
        WorkloadIdentityConfig on = new WorkloadIdentityConfig(true, template, provider);

        JsonNode disabled = template("arn:role", ", \"WorkloadIdentityConfig\": " + identity.formatted(false));
        provisioner.provision(resource, disabled,
                standalone(ID, template("arn:role", ", \"TargetRoleArn\": \"arn:target\"")));
        verify(associations).update(cluster, "a-1", new UpdatePodIdentityAssociationRequest(null, null, null, null,
                null, off));
        provisioner.provision(resource, template("arn:role", ", \"WorkloadIdentityConfig\": "
                + identity.formatted(true)), standalone(ID, disabled));

        verify(associations).update(cluster, "a-1", new UpdatePodIdentityAssociationRequest(null, null, "", null,
                null, on));
    }

    private static JsonNode template(String role, String more) {
        return props("{\"ClusterName\": \"c\", \"Namespace\": \"apps\", \"ServiceAccount\": \"web\", \"RoleArn\": \""
                + role + "\"" + more + "}");
    }
}
