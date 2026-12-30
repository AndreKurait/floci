package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksAddonInstaller;
import io.floci.aws.services.eks.EksAddonService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.AddonHealth;
import io.floci.aws.services.eks.model.AddonIssue;
import io.floci.aws.services.eks.model.AddonPodIdentityAssociation;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.UpdateAddonRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksAddonCfnProvisionerTest {

    private static final String TYPE = "AWS::EKS::Addon";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/addon";
    private static final List<AddonPodIdentityAssociation> HELD =
            List.of(new AddonPodIdentityAssociation(ROLE, "aws-node"));

    private final EksService eks = mock(EksService.class);
    private final EksAddonService addons = mock(EksAddonService.class);
    private final EksAddonInstaller installer = mock(EksAddonInstaller.class);
    private final EksAddonCfnProvisioner provisioner = new EksAddonCfnProvisioner(eks, addons, installer);
    private final Cluster cluster = new Cluster();
    private final StackResource resource = new StackResource();

    @BeforeEach
    void setUp() {
        resource.setLogicalId("Addon");
        resource.setResourceType(TYPE);
        cluster.setName("c");
        cluster.setStatus(ClusterStatus.ACTIVE);
        when(eks.describeCluster("c")).thenReturn(cluster);
        when(addons.describe(any(), anyString())).thenAnswer(call -> addon(call.getArgument(1), "ACTIVE"));
    }

    @Test
    void theStackWaitsUntilTheAddonIsInstalled() {
        // Catches: a resource that depends on the add-on made before the node serves what the add-on brings.
        when(installer.describe(cluster, "vpc-cni")).thenReturn(addon("vpc-cni", "CREATING"),
                addon("vpc-cni", "ACTIVE"));

        provisioner.provision(resource, template("vpc-cni", ""), standalone(null, null));

        verify(installer, times(2)).describe(cluster, "vpc-cni");
        assertEquals("c|vpc-cni", resource.getPhysicalId());
        assertEquals("arn:vpc-cni", resource.getAttributes().get("Arn"));
    }

    @Test
    void theAddonWaitsForAClusterThatIsStillStarting() {
        // Catches: an add-on asked of a cluster the stack only names before that cluster takes one.
        Cluster starting = new Cluster();
        starting.setStatus(ClusterStatus.CREATING);
        when(eks.describeCluster("c")).thenReturn(starting, cluster);
        when(installer.describe(cluster, "vpc-cni")).thenReturn(addon("vpc-cni", "ACTIVE"));

        provisioner.provision(resource, template("vpc-cni", ""), standalone(null, null));

        verify(installer).create(eq(cluster), any());
        verify(installer, never()).create(eq(starting), any());
    }

    @Test
    void anAddonThatFailedFailsItsResourceWithItsReason() {
        // Catches: a stack complete with an add-on that was not installed.
        Addon failed = new Addon("arn:vpc-cni", "vpc-cni", "v1", "c", "CREATE_FAILED", new AddonHealth(List.of(
                new AddonIssue("ConfigurationConflict", "conflicts found", List.of("aws-node")))), 1, 1, null, null,
                Map.of(), List.of(), "aws", "eks");
        when(installer.describe(cluster, "vpc-cni")).thenReturn(failed);

        assertRefused("NotStabilized", "Resource of type 'AWS::EKS::Addon' with identifier 'c|vpc-cni' did not "
                + "stabilize: it is CREATE_FAILED. [Issue(Code=ConfigurationConflict, Message=conflicts found, "
                + "ResourceIds=[aws-node])]",
                () -> provisioner.provision(resource, template("vpc-cni", ""),
                        standalone(null, null)));
    }

    @Test
    void anUpdateSendsWhatTheTemplateChangedAndARollbackPutsItBack() {
        // Catches: an update that resets settings the template did not touch, or a rollback that keeps the update's.
        held();
        JsonNode changed = template("vpc-cni", ", \"ConfigurationValues\": \"{}\", \"PodIdentityAssociations\": []");

        provisioner.provision(resource, changed,
                standalone("c|vpc-cni", template("vpc-cni", ", \"ServiceAccountRoleArn\": \"" + ROLE + "\"")));

        verify(addons).update(cluster, "vpc-cni", new UpdateAddonRequest(null, null, null, null, "{}", List.of()));

        assertTrue(provisioner.rollbackUpdate(resource));
        verify(addons).restore(cluster, addon("vpc-cni", "ACTIVE"), HELD);
    }

    @Test
    void aPreservedAddonLeavesItsSoftwareWhenTheStackDeletesOrReplacesIt() {
        // Catches: PreserveOnDelete taking the add-on's software off the cluster.
        held();
        JsonNode preserved = template("vpc-cni", ", \"PreserveOnDelete\": true");
        provisioner.provision(resource, preserved, standalone("c|vpc-cni", template("vpc-cni", "")));
        provisioner.delete(resource, REGION);
        verify(installer).delete(cluster, "vpc-cni", true);

        when(installer.describe(cluster, "coredns")).thenReturn(addon("coredns", "ACTIVE"));
        ProvisionContext replacing = standalone("c|vpc-cni", preserved);
        provisioner.provision(resource, template("coredns", ""), replacing);
        ReplacementCleanup.record(resource, replacing, Map.of());
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(installer, times(2)).delete(cluster, "vpc-cni", true);
        provisioner.delete(resource, REGION);
        verify(installer).delete(cluster, "coredns", false);
    }

    @Test
    void aRollbackForgetsThePreservationOfTheUpdate() {
        // Catches: the software of an add-on staying on the cluster for a template that was rolled back.
        held();
        provisioner.provision(resource, template("vpc-cni", ", \"PreserveOnDelete\": true"),
                standalone("c|vpc-cni", template("vpc-cni", "")));
        assertTrue(provisioner.rollbackUpdate(resource));

        provisioner.delete(resource, REGION);

        verify(installer).delete(cluster, "vpc-cni", false);
        verify(addons, never()).restore(any(), any(), any());
    }

    @Test
    void aRollbackDeletesTheAddonThatTheUpdateMadeInPlaceOfOneThatWasGone() {
        // Catches: an add-on left on the cluster after the update that made it was rolled back.
        resource.setPhysicalId("c|vpc-cni");
        when(addons.find(cluster, "vpc-cni")).thenReturn(Optional.empty());
        when(installer.describe(cluster, "vpc-cni")).thenReturn(addon("vpc-cni", "ACTIVE"));
        provisioner.provision(resource, template("vpc-cni", ""), standalone("c|vpc-cni", template("vpc-cni", "")));
        verify(installer).create(any(), any());

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(installer).delete(cluster, "vpc-cni", false);
        verify(addons, never()).restore(any(), any(), any());
    }

    @Test
    void anotherNamespaceForTheSameAddonIsRefused() {
        // Catches: the replacement of an add-on whose name the cluster still has.
        held();
        assertRefused("ValidationError", CfnExceptions.customNamedReplacement("vpc-cni").getMessage(),
                () -> provisioner.provision(resource,
                        template("vpc-cni", ", \"NamespaceConfig\": {\"Namespace\": \"tools\"}"),
                        standalone("c|vpc-cni", template("vpc-cni", ""))));

        verify(installer, never()).create(any(), any());
    }

    @Test
    void aTemplateThatSetsTheReadOnlyArnInstallsNothing() {
        assertRefused("InvalidRequest", "Arn is a ReadOnly property which cannot be specified in the template",
                () -> provisioner.provision(resource, template("vpc-cni", ", \"Arn\": \"arn:vpc-cni\""),
                        standalone(null, null)));

        verify(installer, never()).create(any(), any());
    }

    private void held() {
        resource.setPhysicalId("c|vpc-cni");
        when(addons.find(cluster, "vpc-cni")).thenReturn(Optional.of(addon("vpc-cni", "ACTIVE")));
        when(addons.associationsOf(cluster, addon("vpc-cni", "ACTIVE"))).thenReturn(HELD);
    }

    private static JsonNode template(String name, String more) {
        return json("{\"ClusterName\": \"c\", \"AddonName\": \"" + name + "\"" + more + "}");
    }

    private static Addon addon(String name, String status) {
        return new Addon("arn:" + name, name, "v1", "c", status, new AddonHealth(List.of()), 1, 1, null, null,
                Map.of(), List.of("arn:association"), "aws", "eks");
    }
}
