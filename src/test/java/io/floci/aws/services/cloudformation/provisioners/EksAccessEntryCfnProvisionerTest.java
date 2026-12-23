package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.AccessEntry;
import io.floci.aws.services.eks.model.AccessScope;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAccessEntryRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksAccessEntryCfnProvisionerTest {

    private static final String TYPE = "AWS::EKS::AccessEntry";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:eks:us-east-1:000000000000:access-entry/c/role/000000000000/dev/1";
    private static final String DEV = "arn:aws:iam::000000000000:role/dev";
    private static final String VIEW = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy";
    private static final String EDIT = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSEditPolicy";
    private static final String OUTSIDE = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSAdminPolicy";
    private static final AccessScope CLUSTER_WIDE = new AccessScope("cluster", List.of());
    private static final AccessScope APPS = new AccessScope("namespace", List.of("apps"));

    private final EksService eks = mock(EksService.class);
    private final CfnEksAccessEntries entries = mock(CfnEksAccessEntries.class);
    private final EksAccessEntryCfnProvisioner provisioner = new EksAccessEntryCfnProvisioner(eks, entries);
    private final Cluster cluster = new Cluster();
    private final StackResource resource = ProvisionContexts.resource(TYPE, "Entry");

    @BeforeEach
    void setUp() {
        cluster.setName("c");
        cluster.setStatus(ClusterStatus.ACTIVE);
        when(eks.describeCluster("c")).thenReturn(cluster);
    }

    @Test
    void theEntryIsMadeOnceItsClusterIsUpAndThenGetsItsPolicies() {
        // Catches: an entry of a cluster of the same stack refused because the control plane still starts.
        Cluster starting = new Cluster();
        starting.setStatus(ClusterStatus.CREATING);
        when(eks.describeCluster("c")).thenReturn(starting, cluster);
        when(entries.create(any(), any(), any())).thenReturn(entry("dev", List.of("a")));

        provisioner.provision(resource, props("""
                {"ClusterName": "c", "PrincipalArn": "%s", "Username": "dev", "KubernetesGroups": ["a"],
                 "AccessPolicies": [{"PolicyArn": "%s", "AccessScope": {"Type": "namespace", "Namespaces": ["apps"]}}],
                 "Tags": [{"Key": "team", "Value": "core"}]}
                """.formatted(DEV, VIEW)), standalone(null, null));

        InOrder calls = inOrder(entries);
        calls.verify(entries).create(cluster, new CreateAccessEntryRequest(DEV, null, "dev", List.of("a"),
                Map.of("team", "core"), null), REGION);
        calls.verify(entries).associate(cluster, DEV, VIEW, APPS, REGION);
        assertEquals(ARN, resource.getPhysicalId());
        assertEquals(ARN, resource.getAttributes().get("AccessEntryArn"));
    }

    @Test
    void anEntryWhosePolicyIsRefusedIsRemovedAgain() {
        // Catches: a principal left with an entry on the cluster by a stack that failed.
        AwsException refusal = new AwsException("AccessDenied", "no", 403);
        when(entries.create(any(), any(), any())).thenReturn(entry("dev", List.of()));
        when(entries.find(ARN)).thenReturn(Optional.of(entry("dev", List.of())));
        doThrow(refusal).when(entries).associate(any(), anyString(), anyString(), any(), anyString());

        assertSame(refusal, assertThrows(AwsException.class, () -> provisioner.provision(resource,
                template("dev", VIEW), standalone(null, null))));

        verify(entries).delete(cluster, DEV, REGION);
    }

    @Test
    void anUpdateRemovesThePolicyItsTemplateDropsAndARollbackPutsItBack() {
        // Catches: access a template no longer lists staying, or access given outside the stack going.
        held();

        provisioner.provision(resource, template("ops", EDIT), standalone(ARN, template("dev", VIEW)));

        verify(entries).update("c", DEV, "ops", null, REGION);
        verify(entries).associate(cluster, DEV, EDIT, CLUSTER_WIDE, REGION);
        verify(entries).disassociate(cluster, DEV, VIEW, REGION);
        verify(entries, never()).disassociate(cluster, DEV, OUTSIDE, REGION);

        assertTrue(provisioner.rollbackUpdate(resource));
        verify(entries).update("c", DEV, "dev", List.of("a"), REGION);
        verify(entries).associate(cluster, DEV, VIEW, APPS, REGION);
        verify(entries).disassociate(cluster, DEV, EDIT, REGION);
        assertNull(resource.getAttributes().get(EksMemberProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateOfTheTagsAloneLeavesTheIdentity() {
        // Catches: an update asking for eks:UpdateAccessEntry though the template's identity stayed.
        held();
        JsonNode tagged = props("""
                {"ClusterName": "c", "PrincipalArn": "%s", "Username": "dev", "Tags": [{"Key": "team", "Value": "b"}]}
                """.formatted(DEV));

        provisioner.provision(resource, tagged, standalone(ARN, props("""
                {"ClusterName": "c", "PrincipalArn": "%s", "Username": "dev"}
                """.formatted(DEV))));

        verify(entries, never()).update(anyString(), anyString(), any(), any(), anyString());
        verify(entries).tag(ARN, Map.of("team", "b"), REGION);
    }

    @Test
    void anotherTypeForTheSamePrincipalIsRefused() {
        // Catches: the replacement of an entry whose principal still holds the one being replaced.
        held();
        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource, props("""
                {"ClusterName": "c", "PrincipalArn": "%s", "Type": "EC2_LINUX"}
                """.formatted(DEV)), standalone(ARN, template("dev", VIEW))));

        assertEquals("ValidationError", refused.getErrorCode());
        verify(entries, never()).create(any(), any(), any());
    }

    @Test
    void theEntryOfAClusterBeingDeletedNeedsNoDelete() {
        // Catches: a stack stuck on an entry that goes with its cluster.
        when(entries.find(ARN)).thenReturn(Optional.of(entry("dev", List.of())));
        provisioner.delete(TYPE, ARN, REGION);
        verify(entries).delete(cluster, DEV, REGION);

        cluster.setStatus(ClusterStatus.DELETING);
        provisioner.delete(TYPE, ARN, REGION);
        verify(entries).delete(eq(cluster), anyString(), anyString());
    }

    private void held() {
        resource.setPhysicalId(ARN);
        when(entries.find(ARN)).thenReturn(Optional.of(entry("dev", List.of("a"))));
        when(entries.policies(cluster, DEV)).thenReturn(Map.of(VIEW, APPS, OUTSIDE, CLUSTER_WIDE));
    }

    private static JsonNode template(String username, String policy) {
        return props("""
                {"ClusterName": "c", "PrincipalArn": "%s", "Username": "%s",
                 "AccessPolicies": [{"PolicyArn": "%s", "AccessScope": {"Type": "cluster"}}]}
                """.formatted(DEV, username, policy));
    }

    private static AccessEntry entry(String username, List<String> groups) {
        return new AccessEntry(ARN, "c", DEV, "STANDARD", username, groups, Map.of(), 1, 1);
    }
}
