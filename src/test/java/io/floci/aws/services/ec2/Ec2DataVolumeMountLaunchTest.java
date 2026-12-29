package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A catalog image that declares a managed data-volume mount boots from the same AMI whether or not a launch maps
 * a volume at that device, as one AMI does on EC2 whatever its launches map: the mount applies only to launches
 * that map one snapshot-free volume there. Drives the real catalog, resolver and Query handler; only Docker launch
 * is mocked.
 */
class Ec2DataVolumeMountLaunchTest {
    private static final String REGION = "us-east-1";
    private static final Ec2ImageCatalog.VolumeMount DATA =
            new Ec2ImageCatalog.VolumeMount("/dev/sdf", "/var/lib/engine/data", "ext4");

    @TempDir
    Path directory;

    private Ec2QueryHandler handler;
    private Ec2ContainerManager containerManager;

    @BeforeEach
    void createServiceWithAMountedDataVolumeImage() throws Exception {
        Path file = directory.resolve("images.yaml");
        Files.writeString(file, """
                includeDefaultImages: true
                images:
                  - imageId: ami-0123456789abcdef0
                    dockerImage: example/engine:1
                    name: engine
                    description: engine with a managed data volume
                    architecture: x86_64
                    creationDate: '2026-11-06T00:00:00.000Z'
                    guestRuntime: image
                    volumeMounts:
                      - device: /dev/sdf
                        target: /var/lib/engine/data
                        filesystem: ext4
                  - imageId: ami-0123456789abcdef1
                    dockerImage: example/engine:2
                    name: engine-local
                    description: engine with its data on a volume or on the local disk
                    architecture: x86_64
                    creationDate: '2026-11-06T00:00:00.000Z'
                    guestRuntime: image
                    volumeMounts:
                      - device: /dev/sdf
                        target: /var/lib/engine/data
                        filesystem: ext4
                        instanceStore: true
                      - device: /dev/sdb
                        target: /var/log/engine
                        filesystem: ext4
                """);
        Ec2ImageCatalog catalog = new Ec2ImageCatalog(file);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services().ec2().mock()).thenReturn(false);
        containerManager = mock(Ec2ContainerManager.class);
        Ec2Service service = new Ec2Service(config, containerManager, mock(Ec2PortForwardManager.class),
                new AmiImageResolver(catalog), catalog, new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory("000000000000"));
        handler = new Ec2QueryHandler(service, config, null, null, null, null, mock(RegionResolver.class));
    }

    @Test
    void aLaunchThatMapsTheDeclaredDeviceGetsTheManagedMount() {
        Response response = runInstances("BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "10", "BlockDeviceMapping.1.Ebs.VolumeType", "gp3");

        assertEquals(200, response.getStatus(), response.getEntity().toString());
        assertEquals(List.of(DATA), launchedImage().volumeMounts());
    }

    @Test
    void aLaunchWithoutTheDeclaredDeviceBootsTheSameImageWithoutAManagedMount() {
        Response response = runInstances("BlockDeviceMapping.1.DeviceName", "/dev/sdb",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "7", "BlockDeviceMapping.1.Ebs.VolumeType", "gp3");

        assertEquals(200, response.getStatus(), response.getEntity().toString());
        ResolvedAmiImage launched = launchedImage();
        assertEquals("example/engine:1", launched.dockerImage());
        assertEquals(ResolvedAmiImage.IMAGE_RUNTIME, launched.guestRuntime());
        assertTrue(launched.volumeMounts().isEmpty());
    }

    @Test
    void aLaunchWithNoBlockDeviceMappingsBootsWithoutAManagedMount() {
        Response response = runInstances();

        assertEquals(200, response.getStatus(), response.getEntity().toString());
        assertTrue(launchedImage().volumeMounts().isEmpty());
    }

    @Test
    void aSuppressedDeclaredDeviceBootsWithoutAManagedMount() {
        Response response = runInstances("BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.NoDevice", "");

        assertEquals(200, response.getStatus(), response.getEntity().toString());
        assertTrue(launchedImage().volumeMounts().isEmpty());
    }

    /** EC2 attaches the NVMe instance store volumes of a type by itself; only a mount that asks for one gets it. */
    @Test
    void aTypeWithLocalDisksHasTheMountOnItsLocalDiskWhereTheLaunchMapsNoVolume() {
        launch("ami-0123456789abcdef1", "i3.large");

        assertEquals(List.of(new Ec2ImageCatalog.VolumeMount("/dev/nvme1n1", "/var/lib/engine/data", "ext4", true)),
                launchedImage().volumeMounts());
    }

    @Test
    void aVolumeThatTheLaunchMapsGoesBeforeTheLocalDisk() {
        launch("ami-0123456789abcdef1", "i3.large", "BlockDeviceMapping.1.DeviceName", "/dev/sdf",
                "BlockDeviceMapping.1.Ebs.VolumeSize", "10");

        assertEquals(List.of(new Ec2ImageCatalog.VolumeMount("/dev/sdf", "/var/lib/engine/data", "ext4", true)),
                launchedImage().volumeMounts());
    }

    /** The disks of an m3.medium are no NVMe disks, which come only with a mapping that names them. */
    @ParameterizedTest
    @CsvSource({"ami-0123456789abcdef1,m5.large", "ami-0123456789abcdef1,m3.medium", "ami-0123456789abcdef0,i3.large"})
    void noLocalDiskWithoutOneOfTheTypeAndAMountOfTheImageForIt(String image, String type) {
        launch(image, type);

        assertTrue(launchedImage().volumeMounts().isEmpty());
    }

    private Response runInstances(String... entries) {
        return launch("ami-0123456789abcdef0", "m5.large", entries);
    }

    private Response launch(String image, String type, String... entries) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("ImageId", image);
        params.add("InstanceType", type);
        params.add("MinCount", "1");
        params.add("MaxCount", "1");
        for (int i = 0; i < entries.length; i += 2) {
            params.add(entries[i], entries[i + 1]);
        }
        return handler.handle("RunInstances", params, REGION);
    }

    private ResolvedAmiImage launchedImage() {
        ArgumentCaptor<ResolvedAmiImage> resolved = ArgumentCaptor.forClass(ResolvedAmiImage.class);
        verify(containerManager).launch(any(), resolved.capture(), any(), eq(REGION), any(), any(), any(), any(), any(),
                any());
        return resolved.getValue();
    }
}
