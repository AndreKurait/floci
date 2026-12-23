package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.InvalidParameterException;
import software.amazon.awssdk.services.eks.model.Nodegroup;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eks.model.Taint;
import software.amazon.awssdk.services.eks.model.TaintEffect;
import software.amazon.awssdk.services.eks.model.Update;
import software.amazon.awssdk.services.eks.model.UpdateNodegroupConfigRequest;
import software.amazon.awssdk.services.eks.model.UpdateStatus;
import software.amazon.awssdk.services.eks.model.UpdateType;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** UpdateNodegroupConfig and UpdateNodegroupVersion, and the updates they record, through the AWS SDK's EKS client. */
@QuarkusTest
class EksNodegroupUpdatesSdkIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String GROUP = "workers";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    Ec2Service ec2Service;

    private final String cluster = "ng-updates-" + UUID.randomUUID().toString().substring(0, 8);
    private EksClient eks;

    @BeforeEach
    void createCluster() {
        eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        eks.createCluster(r -> r.name(cluster).version("1.31").roleArn("arn:aws:iam::" + ACCOUNT + ":role/eks-role"));
    }

    @AfterEach
    void deleteCluster() {
        eks.deleteCluster(r -> r.name(cluster));
        eks.close();
    }

    @Test
    void theConfigUpdateMergesLabelsAndTaintsAndIsRecordedForTheNodegroupAlone() {
        // Catches: labels and taints that replace the group's others, sizes a request leaves out being reset, and an
        // update that only shows among the cluster's own.
        eks.createNodegroup(r -> r.clusterName(cluster).nodegroupName(GROUP).nodeRole(nodeRole()).subnets("subnet-1")
                .labels(Map.of("keep", "1", "drop", "2")).scalingConfig(s -> s.minSize(1).maxSize(3).desiredSize(2))
                .taints(taint("gone", "x", TaintEffect.NO_EXECUTE), taint("kept", "old", TaintEffect.NO_SCHEDULE)));
        createPlainGroup("other");

        Consumer<UpdateNodegroupConfigRequest.Builder> request = r -> r.clusterName(cluster).nodegroupName(GROUP)
                .clientRequestToken("one")
                .labels(l -> l.addOrUpdateLabels(Map.of("new", "3")).removeLabels("drop", "never-there"))
                .taints(t -> t.addOrUpdateTaints(taint("kept", "new", TaintEffect.NO_SCHEDULE))
                        .removeTaints(taint("gone", "x", TaintEffect.NO_EXECUTE)))
                .scalingConfig(s -> s.maxSize(5)).updateConfig(u -> u.maxUnavailable(2));
        Update update = eks.updateNodegroupConfig(request).update();

        assertEquals(UpdateType.CONFIG_UPDATE, update.type());
        assertEquals(UpdateStatus.SUCCESSFUL, update.status());
        assertEquals(Map.of("LabelsToAdd", "{\"new\":\"3\"}", "LabelsToRemove", "[\"drop\",\"never-there\"]",
                "TaintsToAdd", "[{\"key\":\"kept\",\"value\":\"new\",\"effect\":\"NO_SCHEDULE\"}]",
                "TaintsToRemove", "[{\"key\":\"gone\",\"value\":\"x\",\"effect\":\"NO_EXECUTE\"}]",
                "MaxSize", "5", "MaxUnavailable", "2"), params(update));
        Nodegroup updated = describe(GROUP);
        assertEquals(Map.of("keep", "1", "new", "3"), updated.labels());
        assertEquals(List.of(taint("kept", "new", TaintEffect.NO_SCHEDULE)), updated.taints());
        assertEquals(List.of(1, 5, 2), List.of(updated.scalingConfig().minSize(), updated.scalingConfig().maxSize(),
                updated.scalingConfig().desiredSize()));
        assertEquals(2, updated.updateConfig().maxUnavailable());

        assertEquals(update.id(), eks.updateNodegroupConfig(request).update().id());
        assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupConfig(
                request.andThen(r -> r.scalingConfig(s -> s.maxSize(6)))));
        assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupConfig(
                r -> r.clusterName(cluster).nodegroupName(GROUP)));
        assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupConfig(
                r -> r.clusterName(cluster).nodegroupName(GROUP).scalingConfig(s -> s.minSize(9))));
        assertThrows(ResourceNotFoundException.class, () -> eks.updateNodegroupConfig(
                r -> r.clusterName(cluster).nodegroupName("none").scalingConfig(s -> s.maxSize(6))));
        assertEquals(5, describe(GROUP).scalingConfig().maxSize());

        assertEquals(List.of(update.id()), updates(GROUP));
        assertEquals(List.of(), updates("other"));
        assertEquals(List.of(), updates(null));
        assertEquals(update, eks.describeUpdate(r -> r.name(cluster).nodegroupName(GROUP).updateId(update.id()))
                .update());
        // "This parameter is required if the update is a node group update" (DescribeUpdate, nodegroupName).
        for (String named : new String[] {null, "other", "none"}) {
            assertThrows(ResourceNotFoundException.class, () -> eks.describeUpdate(
                    r -> r.name(cluster).nodegroupName(named).updateId(update.id())), named);
        }
    }

    @Test
    void theVersionUpdateMovesAReleaseAndRefusesAVersionAboveTheClusters() {
        // Catches: a group moved past its cluster or back by more than one minor version, a request with no version
        // that changes the Kubernetes version, and a launch template version that isn't stored.
        String template = "ng-updates-" + UUID.randomUUID().toString().substring(0, 8);
        ec2Service.createLaunchTemplate("us-east-1", template, new LaunchTemplateData(), null, null);
        ec2Service.createLaunchTemplateVersion("us-east-1", null, template, "1", new LaunchTemplateData());
        eks.createNodegroup(r -> r.clusterName(cluster).nodegroupName(GROUP).nodeRole(nodeRole()).subnets("subnet-1")
                .releaseVersion("1.31.0-old").launchTemplate(l -> l.name(template).version("1")));

        for (String refused : List.of("1.32", "1.29", "two")) {
            assertThrows(InvalidParameterException.class, () -> eks.updateNodegroupVersion(
                    r -> r.clusterName(cluster).nodegroupName(GROUP).version(refused)), refused);
        }
        Update latest = eks.updateNodegroupVersion(r -> r.clusterName(cluster).nodegroupName(GROUP).force(true))
                .update();
        String release = describe(GROUP).releaseVersion();
        assertEquals(UpdateType.VERSION_UPDATE, latest.type());
        assertEquals(Map.of("Version", "1.31", "ReleaseVersion", release), params(latest));
        assertNotEquals("1.31.0-old", release);

        Update back = eks.updateNodegroupVersion(r -> r.clusterName(cluster).nodegroupName(GROUP).version("1.30")
                .releaseVersion("1.30.4-20240904")).update();
        assertEquals(Map.of("Version", "1.30", "ReleaseVersion", "1.30.4-20240904"), params(back));
        assertEquals("1.30", describe(GROUP).version());

        Update templated = eks.updateNodegroupVersion(r -> r.clusterName(cluster).nodegroupName(GROUP).version("1.31")
                .launchTemplate(l -> l.name(template).version("2"))).update();
        assertEquals(Map.of("Version", "1.31", "LaunchTemplateName", template, "LaunchTemplateVersion", "2"),
                params(templated));
        assertEquals("2", describe(GROUP).launchTemplate().version());
        assertEquals("1.31", describe(GROUP).version());
        assertEquals(List.of(latest.id(), back.id(), templated.id()), updates(GROUP));
        ec2Service.deleteLaunchTemplate("us-east-1", null, template);
    }

    private void createPlainGroup(String name) {
        eks.createNodegroup(r -> r.clusterName(cluster).nodegroupName(name).nodeRole(nodeRole()).subnets("subnet-1"));
    }

    private Nodegroup describe(String name) {
        return eks.describeNodegroup(r -> r.clusterName(cluster).nodegroupName(name)).nodegroup();
    }

    private List<String> updates(String nodegroup) {
        return eks.listUpdates(r -> r.name(cluster).nodegroupName(nodegroup)).updateIds();
    }

    private static Map<String, String> params(Update update) {
        Map<String, String> params = new LinkedHashMap<>();
        update.params().forEach(param -> params.put(param.typeAsString(), param.value()));
        return params;
    }

    private static Taint taint(String key, String value, TaintEffect effect) {
        return Taint.builder().key(key).value(value).effect(effect).build();
    }

    private static String nodeRole() {
        return "arn:aws:iam::" + ACCOUNT + ":role/node-role";
    }
}
