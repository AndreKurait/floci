package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SnapStart with {@code ApplyOn=PublishedVersions} is refused for what the SnapStart guide says it does
 * not support: a runtime other than Java 11 and later, Python 3.12 and later or .NET 8 and later, Amazon
 * EFS, and ephemeral storage above 512 MB. A refusal changes nothing: the function is not created, or
 * keeps the configuration it had.
 */
class LambdaSnapStartCompatibilityTest {

    private static final String REGION = "us-east-1";
    private static final Map<String, Object> PUBLISHED_VERSIONS = Map.of("ApplyOn", "PublishedVersions");
    private static final List<Map<String, Object>> EFS_ACCESS_POINT = List.of(Map.of(
            "Arn", "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
            "LocalMountPath", "/mnt/shared"));

    @TempDir
    Path codeDirectory;

    private LambdaService service;

    @BeforeEach
    void setUp() {
        LambdaFunctionStore store = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        Ec2Service ec2 = mock(Ec2Service.class);
        doAnswer(call -> {
            Runnable save = call.getArgument(1);
            save.run();
            return null;
        }).when(ec2).runWithSubnetReferencesHeld(eq(REGION), any());
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-0123456789abcdef0");
        subnet.setVpcId("vpc-0123456789abcdef0");
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-0123456789abcdef0");
        group.setVpcId(subnet.getVpcId());
        when(ec2.describeSubnetsForNewResources(REGION, List.of(subnet.getSubnetId()))).thenReturn(List.of(subnet));
        when(ec2.describeSecurityGroups(REGION, List.of(group.getGroupId()), List.of(), Map.of()))
                .thenReturn(List.of(group));
        service = new LambdaService(store, new WarmPool(), new CodeStore(codeDirectory), new ZipExtractor(), null,
                regionResolver, storageFactory, ec2);
    }

    private static Map<String, Object> request(String name, String runtime) {
        return new HashMap<>(Map.of(
                "FunctionName", name,
                "Runtime", runtime,
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler"));
    }

    private static Map<String, Object> vpcConfig() {
        return Map.of(
                "SubnetIds", List.of("subnet-0123456789abcdef0"),
                "SecurityGroupIds", List.of("sg-0123456789abcdef0"));
    }

    private static void assertRefused(AwsException error) {
        assertEquals("InvalidParameterValueException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(error.getMessage().startsWith("SnapStart is not supported"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"java11", "java17", "java21", "java25", "java11.al2023", "java17.al2023",
            "python3.12", "python3.13", "python3.14", "dotnet8", "dotnet10"})
    void createFunctionAcceptsSnapStartOnASupportedRuntime(String runtime) {
        Map<String, Object> request = request("snap-supported", runtime);
        request.put("SnapStart", PUBLISHED_VERSIONS);

        LambdaFunction created = service.createFunction(REGION, request);

        assertEquals("PublishedVersions", created.getSnapStartApplyOn());
    }

    @ParameterizedTest
    @ValueSource(strings = {"nodejs20.x", "nodejs24.x", "java8", "java8.al2", "java8.al2023", "python3.11",
            "python3.9", "dotnet6", "ruby3.4", "go1.x", "provided.al2", "provided.al2023"})
    void createFunctionRejectsSnapStartOnAnUnsupportedRuntimeAndStoresNothing(String runtime) {
        Map<String, Object> request = request("snap-unsupported", runtime);
        request.put("SnapStart", PUBLISHED_VERSIONS);

        AwsException error = assertThrows(AwsException.class, () -> service.createFunction(REGION, request));

        assertRefused(error);
        assertTrue(error.getMessage().contains(runtime), error.getMessage());
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"nodejs20.x", "python3.11", "java8.al2"})
    void createFunctionAcceptsAnUnsupportedRuntimeWhenSnapStartIsOff(String runtime) {
        Map<String, Object> noneRequest = request("snap-none", runtime);
        noneRequest.put("SnapStart", Map.of("ApplyOn", "None"));
        Map<String, Object> absentRequest = request("snap-absent", runtime);

        assertEquals("None", service.createFunction(REGION, noneRequest).getSnapStartApplyOn());
        assertEquals("None", service.createFunction(REGION, absentRequest).getSnapStartApplyOn());
    }

    @Test
    void createFunctionAcceptsSnapStartOnAContainerImageFunctionWithoutARuntime() {
        Map<String, Object> request = request("snap-image", "java21");
        request.remove("Runtime");
        request.remove("Handler");
        request.put("PackageType", "Image");
        request.put("ImageUri", "myrepo/myimage:latest");
        request.put("SnapStart", PUBLISHED_VERSIONS);

        LambdaFunction created = service.createFunction(REGION, request);

        assertEquals("PublishedVersions", created.getSnapStartApplyOn());
    }

    @Test
    void createFunctionRejectsSnapStartTogetherWithAFileSystem() {
        Map<String, Object> request = request("snap-efs", "java21");
        request.put("VpcConfig", vpcConfig());
        request.put("FileSystemConfigs", EFS_ACCESS_POINT);
        request.put("SnapStart", PUBLISHED_VERSIONS);

        AwsException error = assertThrows(AwsException.class, () -> service.createFunction(REGION, request));

        assertRefused(error);
        assertTrue(error.getMessage().contains("EFS"), error.getMessage());
        assertTrue(service.listFunctions(REGION).isEmpty());
    }

    @Test
    void createFunctionRejectsSnapStartWithEphemeralStorageAbove512AndAcceptsExactly512() {
        Map<String, Object> large = request("snap-large-tmp", "java21");
        large.put("EphemeralStorage", Map.of("Size", 513));
        large.put("SnapStart", PUBLISHED_VERSIONS);
        Map<String, Object> exact = request("snap-exact-tmp", "java21");
        exact.put("EphemeralStorage", Map.of("Size", 512));
        exact.put("SnapStart", PUBLISHED_VERSIONS);

        AwsException error = assertThrows(AwsException.class, () -> service.createFunction(REGION, large));

        assertRefused(error);
        assertTrue(error.getMessage().contains("512 MB"), error.getMessage());
        assertEquals("PublishedVersions", service.createFunction(REGION, exact).getSnapStartApplyOn());
    }

    @Test
    void createFunctionAcceptsLargeEphemeralStorageWithoutSnapStart() {
        Map<String, Object> request = request("tmp-without-snap", "java21");
        request.put("EphemeralStorage", Map.of("Size", 2048));

        assertEquals(2048, service.createFunction(REGION, request).getEphemeralStorageSize());
    }

    @Test
    void updateFunctionConfigurationAcceptsSnapStartOnASupportedRuntime() {
        service.createFunction(REGION, request("snap-update", "python3.12"));

        LambdaFunction updated = service.updateFunctionConfiguration(REGION, "snap-update",
                Map.of("SnapStart", PUBLISHED_VERSIONS));

        assertEquals("PublishedVersions", updated.getSnapStartApplyOn());
    }

    @Test
    void updateFunctionConfigurationRejectsEnablingSnapStartOnAnUnsupportedRuntime() {
        service.createFunction(REGION, request("snap-update-node", "nodejs20.x"));

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "snap-update-node",
                        Map.of("SnapStart", PUBLISHED_VERSIONS)));

        assertRefused(error);
        assertEquals("None", service.getFunction(REGION, "snap-update-node").getSnapStartApplyOn());
    }

    @Test
    void updateFunctionConfigurationRejectsAnUnsupportedRuntimeForAFunctionWithSnapStart() {
        Map<String, Object> request = request("snap-runtime-change", "java21");
        request.put("SnapStart", PUBLISHED_VERSIONS);
        service.createFunction(REGION, request);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "snap-runtime-change",
                        Map.of("Runtime", "nodejs20.x", "Description", "changed")));

        assertRefused(error);
        LambdaFunction unchanged = service.getFunction(REGION, "snap-runtime-change");
        assertEquals("java21", unchanged.getRuntime());
        assertTrue(unchanged.getDescription() == null || unchanged.getDescription().isEmpty());
    }

    @Test
    void updateFunctionConfigurationAcceptsTurningSnapStartOffWithAnUnsupportedRuntime() {
        Map<String, Object> request = request("snap-off-and-runtime", "java21");
        request.put("SnapStart", PUBLISHED_VERSIONS);
        service.createFunction(REGION, request);

        LambdaFunction updated = service.updateFunctionConfiguration(REGION, "snap-off-and-runtime",
                Map.of("Runtime", "nodejs20.x", "SnapStart", Map.of()));

        assertEquals("nodejs20.x", updated.getRuntime());
        assertEquals("None", updated.getSnapStartApplyOn());
    }

    @Test
    void updateFunctionConfigurationRejectsEphemeralStorageAbove512ForAFunctionWithSnapStart() {
        Map<String, Object> request = request("snap-update-tmp", "java21");
        request.put("SnapStart", PUBLISHED_VERSIONS);
        service.createFunction(REGION, request);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "snap-update-tmp",
                        Map.of("EphemeralStorage", Map.of("Size", 1024))));

        assertRefused(error);
        assertEquals(512, service.getFunction(REGION, "snap-update-tmp").getEphemeralStorageSize());
    }

    @Test
    void updateFunctionConfigurationRejectsEnablingSnapStartOnAFunctionWithLargeEphemeralStorage() {
        Map<String, Object> request = request("snap-enable-tmp", "java21");
        request.put("EphemeralStorage", Map.of("Size", 1024));
        service.createFunction(REGION, request);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "snap-enable-tmp",
                        Map.of("SnapStart", PUBLISHED_VERSIONS)));

        assertRefused(error);
        assertEquals("None", service.getFunction(REGION, "snap-enable-tmp").getSnapStartApplyOn());
    }

    @Test
    void updateFunctionConfigurationRejectsAFileSystemForAFunctionWithSnapStart() {
        Map<String, Object> request = request("snap-update-efs", "java21");
        request.put("SnapStart", PUBLISHED_VERSIONS);
        service.createFunction(REGION, request);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateFunctionConfiguration(REGION, "snap-update-efs",
                        Map.of("VpcConfig", vpcConfig(), "FileSystemConfigs", EFS_ACCESS_POINT)));

        assertRefused(error);
        LambdaFunction unchanged = service.getFunction(REGION, "snap-update-efs");
        assertTrue(unchanged.getFileSystemConfigs().isEmpty());
        assertTrue(unchanged.getVpcConfig() == null || unchanged.getVpcConfig().isEmpty());
    }

    @Test
    void updateFunctionConfigurationOfAnotherMemberKeepsSnapStartOnAFunctionWithoutAConflict() {
        Map<String, Object> request = request("snap-unrelated", "java21");
        request.put("SnapStart", PUBLISHED_VERSIONS);
        service.createFunction(REGION, request);

        LambdaFunction updated = service.updateFunctionConfiguration(REGION, "snap-unrelated",
                Map.of("Description", "changed", "MemorySize", 512));

        assertEquals("PublishedVersions", updated.getSnapStartApplyOn());
        assertEquals("changed", updated.getDescription());
    }
}
