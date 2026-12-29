package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Image;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(Ec2AdditiveImageCatalogIntegrationTest.Profile.class)
class Ec2AdditiveImageCatalogIntegrationTest {
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            URL resource = Objects.requireNonNull(
                    getClass().getResource("/ec2/additive-image-catalog.yaml"), "Additive catalog test resource");
            return Map.of("floci.services.ec2.image-catalog-path", Path.of(URI.create(resource.toString())).toString(),
                    "floci.storage.mode", "memory", "floci.services.ec2.mock", "true",
                    "floci.services.ec2.vpc-networks.enabled", "false");
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = PartitionCleanup.strict();

    private Ec2Client ec2;

    @BeforeEach
    void openClient() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), "111111111111", Region.US_EAST_1);
        cleanup.register(ec2::close);
    }

    @ParameterizedTest
    @CsvSource({"x86_64,t3.micro", "arm64,t4g.micro"})
    void publicSsmAmiStillLaunchesAnOwnedHostAlongsideLocalImages(String architecture, String type) {
        SsmClient ssm = AwsTestClients.create(SsmClient.builder(), "111111111111", Region.US_EAST_1);
        cleanup.register(ssm::close);
        String parameter = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-" + architecture;
        String ami = ssm.getParameter(request -> request.name(parameter)).parameter().value();
        Image image = ec2.describeImages(request -> request.imageIds(ami)).images().getFirst();
        assertEquals(architecture, image.architectureAsString());
        assertEquals("arm64", ec2.describeImages(request -> request.imageIds("ami-local-native"))
                .images().getFirst().architectureAsString());
        String token = UUID.randomUUID().toString();
        String name = "catalog-host-" + architecture;
        String instanceId = ec2.runInstances(request -> request.imageId(ami).instanceType(type)
                .minCount(1).maxCount(1).clientToken(token).tagSpecifications(
                        TagSpecification.builder().resourceType("instance")
                                .tags(Tag.builder().key("Name").value(name).build()).build()))
                .instances().getFirst().instanceId();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(instanceId)));
        Instance instance = describe(instanceId);
        assertTrue(instanceId.matches("i-[0-9a-f]{17}"));
        assertEquals(ami, instance.imageId());
        assertEquals(token, instance.clientToken());
        assertEquals(name, instance.tags().stream().filter(tag -> "Name".equals(tag.key()))
                .findFirst().orElseThrow().value());
        ec2.terminateInstances(request -> request.instanceIds(instanceId));
        assertEquals("terminated", describe(instanceId).state().nameAsString());
    }

    @Test
    void registeredLocalImageKeepsItsArchitectureAcrossCopyAndLaunch() {
        String source = ec2.registerImage(request -> request.name("native-worker-release").architecture("arm64"))
                .imageId();
        cleanup.register(() -> ec2.deregisterImage(request -> request.imageId(source)));
        String copy = ec2.copyImage(request -> request.sourceRegion(Region.US_EAST_1.id()).sourceImageId(source)
                .name("copied-native-" + UUID.randomUUID())).imageId();
        cleanup.register(() -> ec2.deregisterImage(request -> request.imageId(copy)));
        assertEquals("arm64", ec2.describeImages(request -> request.imageIds(copy))
                .images().getFirst().architectureAsString());
        String instanceId = ec2.runInstances(request -> request.imageId(copy).instanceType("t4g.micro")
                .minCount(1).maxCount(1)).instances().getFirst().instanceId();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(instanceId)));
        assertEquals(copy, describe(instanceId).imageId());
    }

    private Instance describe(String instanceId) {
        return ec2.describeInstances(request -> request.instanceIds(instanceId))
                .reservations().getFirst().instances().getFirst();
    }
}
