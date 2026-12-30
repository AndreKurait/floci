package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.FargateProfile;
import io.floci.aws.services.eks.model.FargateProfileStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksFargateProfileCfnProvisionerTest {

    private static final String TYPE = "AWS::EKS::FargateProfile";

    private final EksService eks = mock(EksService.class);
    private final EksFargateProfileCfnProvisioner provisioner = new EksFargateProfileCfnProvisioner(eks);
    private final Cluster cluster = new Cluster();
    private final StackResource resource = new StackResource();
    private FargateProfileStatus status = FargateProfileStatus.ACTIVE;

    @BeforeEach
    void setUp() {
        resource.setLogicalId("Profile");
        resource.setResourceType(TYPE);
        cluster.setName("c");
        cluster.setStatus(ClusterStatus.ACTIVE);
        when(eks.describeCluster("c")).thenReturn(cluster);
        when(eks.describeFargateProfile(eq("c"), anyString())).thenAnswer(call -> {
            FargateProfile profile = new FargateProfile();
            profile.setFargateProfileArn("arn:" + call.getArgument(1));
            profile.setStatus(status);
            return profile;
        });
    }

    @Test
    void aProfileWithoutANameKeepsItsGeneratedOneUntilItIsReplaced() {
        // Catches: an unnamed profile made anew by every update, or one replaced under the name it still has.
        provisioner.provision(resource, template("", "apps", "v1"), standalone(null, null));
        String first = resource.getPhysicalId();
        assertTrue(first.startsWith("c|"), first);
        verify(eks).createFargateProfile(eq("c"), argThat(request ->
                Map.of("tier", "web").equals(request.getSelectors().getFirst().getLabels())));

        provisioner.provision(resource, template("", "apps", "v2"), standalone(first, template("", "apps", "v1")));
        assertEquals(first, resource.getPhysicalId());
        verify(eks).createFargateProfile(anyString(), any());

        provisioner.provision(resource, template("", "jobs", "v2"), standalone(first, template("", "apps", "v2")));
        assertNotEquals(first, resource.getPhysicalId());
    }

    @Test
    void theProfileWaitsForAClusterThatIsStillStarting() {
        // Catches: a profile asked of a cluster the stack only names before that cluster takes one.
        Cluster starting = new Cluster();
        starting.setStatus(ClusterStatus.CREATING);
        when(eks.describeCluster("c")).thenReturn(starting, cluster);

        provisioner.provision(resource, template("", "apps", "v1"), standalone(null, null));

        InOrder calls = inOrder(eks);
        calls.verify(eks, times(2)).describeCluster("c");
        calls.verify(eks).createFargateProfile(eq("c"), any());
    }

    @Test
    void aProfileThatFailedFailsItsResourceAndIsDeleted() {
        // Catches: a stack complete with a profile that runs no pod.
        status = FargateProfileStatus.CREATE_FAILED;
        assertRefused("NotStabilized", "Resource of type 'AWS::EKS::FargateProfile' with identifier 'c|p' did not "
                + "stabilize: it is CREATE_FAILED.", () -> provisioner.provision(resource,
                        template("\"FargateProfileName\": \"p\", ", "apps", "v1"), standalone(null, null)));

        verify(eks).deleteFargateProfile("c", "p");
    }

    @Test
    void aNamedProfileIsNotReplacedUnderItsName() {
        // Catches: a replacement that fails halfway because the cluster has the profile it replaces.
        String named = "\"FargateProfileName\": \"p\", ";
        assertRefused("ValidationError", CfnExceptions.customNamedReplacement("p").getMessage(),
                () -> provisioner.provision(resource,
                        template(named, "jobs", "v1"), standalone("c|p", template(named, "apps", "v1"))));

        verify(eks, never()).createFargateProfile(anyString(), any());
    }

    @Test
    void aTemplateThatSetsTheReadOnlyArnMakesNoProfile() {
        assertRefused("InvalidRequest", "Arn is a ReadOnly property which cannot be specified in the template",
                () -> provisioner.provision(resource, template("\"Arn\": \"arn:p\", ", "apps", "v1"),
                        standalone(null, null)));

        verify(eks, never()).createFargateProfile(anyString(), any());
    }

    private static JsonNode template(String named, String namespace, String stage) {
        return json("""
                {"ClusterName": "c", %s"PodExecutionRoleArn": "arn:role",
                 "Selectors": [{"Namespace": "%s", "Labels": [{"Key": "tier", "Value": "web"}]}],
                 "Tags": [{"Key": "stage", "Value": "%s"}]}
                """.formatted(named, namespace, stage));
    }
}
