package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionHandleCfnProvisioner;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WaitConditionTransportTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK = "arn:aws:cloudformation:us-east-1:000000000000:stack/waits/1";
    private static final String BASE = "http://floci:4566";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final S3Service s3 = mock(S3Service.class);
    private final PreSignedUrlGenerator presigner = mock(PreSignedUrlGenerator.class);
    private final WaitConditionSignals signals = new WaitConditionSignals();
    private final ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);

    @Test
    void oneProviderOwnsEachResourceTypeForEitherConfiguredTransport() {
        for (String transport : List.of("s3", "http")) {
            WaitConditionCfnProvisioner wait = waitProvider();
            WaitConditionHandleCfnProvisioner handles = handles(wait, transport);
            CloudFormationResourceRegistry registry = new CloudFormationResourceRegistry(List.of(wait, handles));
            assertSame(wait, registry.forType(WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE).orElseThrow());
            assertSame(handles, registry.forType(WaitConditionCfnProvisioner.HANDLE_TYPE).orElseThrow());
        }
    }

    @Test
    void configuredS3HandleStillUsesVersioningAndTheSignedPutUrl() {
        when(presigner.generatePresignedUrl(eq(BASE), anyString(), eq("signals"), eq("PUT"), eq(604800),
                eq(REGION), eq(ACCOUNT))).thenReturn(BASE + "/signed/signals?signature");
        StackResource resource = handle();

        handles(waitProvider(), "s3").provision(resource, MAPPER.createObjectNode(), context(ACCOUNT, REGION, null));

        assertEquals(BASE + "/signed/signals?signature", resource.getPhysicalId());
        String bucket = resource.getAttributes().get("__FlociWaitConditionBucket");
        verify(s3).createServiceOwnedBucket(bucket, REGION);
        verify(s3).putBucketVersioning(bucket, "Enabled");
        assertEquals(resource.getPhysicalId(), resource.getAttributes().get("Id"));
    }

    @Test
    void configuredHttpHandleIsStoredWithoutCallingS3() {
        StackResource resource = handle();
        handles(waitProvider(), "http").provision(resource, MAPPER.createObjectNode(), context(ACCOUNT, REGION, null));

        String token = WaitConditionSignals.tokenOf(resource.getPhysicalId()).orElseThrow();
        assertTrue(resource.getPhysicalId().startsWith(BASE + WaitConditionSignals.PATH));
        assertEquals(STACK + "/Handle", signals.handleIdForAccountRegion(token, ACCOUNT, REGION).orElseThrow());
        verifyNoInteractions(s3, presigner);
    }

    @Test
    void switchingTheDefaultToS3RetainsAnExistingHttpHandleAndItsSignals() throws Exception {
        StackResource resource = handle();
        WaitConditionCfnProvisioner wait = waitProvider();
        handles(wait, "http").provision(resource, MAPPER.createObjectNode(), context(ACCOUNT, REGION, null));
        String url = resource.getPhysicalId();
        String token = WaitConditionSignals.tokenOf(url).orElseThrow();
        signals.signal(token, MAPPER.readTree("{\"Status\":\"SUCCESS\",\"UniqueId\":\"one\",\"Data\":\"before\"}"));

        handles(wait, "s3").provision(resource, MAPPER.createObjectNode(), context(ACCOUNT, REGION, url));

        assertEquals(url, resource.getPhysicalId());
        assertEquals(Map.of("one", "before"), signals.await(token, 1, Duration.ZERO, STACK).data());
        verifyNoInteractions(s3, presigner);
    }

    @Test
    void switchingTheDefaultToHttpRetainsAnExistingS3Handle() {
        when(presigner.generatePresignedUrl(eq(BASE), anyString(), eq("signals"), eq("PUT"), eq(604800),
                eq(REGION), eq(ACCOUNT))).thenReturn(BASE + "/signed/signals?signature");
        StackResource resource = handle();
        WaitConditionCfnProvisioner wait = waitProvider();
        handles(wait, "s3").provision(resource, MAPPER.createObjectNode(), context(ACCOUNT, REGION, null));
        String url = resource.getPhysicalId();
        clearInvocations(s3, presigner);

        handles(wait, "http").provision(resource, MAPPER.createObjectNode(), context(ACCOUNT, REGION, url));

        assertEquals(url, resource.getPhysicalId());
        verifyNoInteractions(s3, presigner);
    }

    @Test
    void anHttpSignalCannotSatisfyAnotherAccountOrRegion() throws Exception {
        WaitConditionCfnProvisioner wait = waitProvider();
        String token = signals.createHandle(ACCOUNT, STACK + "/Handle");
        signals.signal(token, MAPPER.readTree("{\"Status\":\"SUCCESS\",\"UniqueId\":\"one\",\"Data\":\"private\"}"));
        for (ProvisionContext ctx : List.of(context("111111111111", REGION, null),
                context(ACCOUNT, "us-west-2", null))) {
            StackResource resource = new StackResource();
            resource.setLogicalId("Wait");
            resource.setResourceType(WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE);
            AwsException failure = assertThrows(AwsException.class, () -> wait.provision(resource,
                    MAPPER.createObjectNode().put("Handle", BASE + WaitConditionSignals.PATH + token)
                            .put("Count", 1).put("Timeout", 0), ctx));
            assertEquals("WaitConditionFailed", failure.getErrorCode());
            assertNull(resource.getAttributes().get("Data"));
        }
    }

    @Test
    void parentDeletionCancelsAnActiveS3WaitAndReleasesTheWaitListener() throws Exception {
        String bucket = "floci-internal-cfn-wait-owned";
        when(s3.isServiceOwnedBucket(bucket)).thenReturn(true);
        when(s3.getBucketOwnerAccountId(bucket)).thenReturn(ACCOUNT);
        when(s3.getBucketRegion(bucket)).thenReturn(REGION);
        CountDownLatch scanned = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(s3.listObjectVersions(eq(bucket), eq("signals"), isNull(), eq(1000), isNull(), isNull()))
                .thenAnswer(invocation -> {
                    scanned.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    return new S3Service.ListVersionsResult(List.of(), List.of(), false, null, null);
                });
        WaitConditionSignals.WaitListener listener = mock(WaitConditionSignals.WaitListener.class);
        signals.setWaitListener(listener);
        signals.nestedStackStarted(STACK, "parent");
        WaitConditionCfnProvisioner wait = waitProvider();
        StackResource resource = new StackResource();
        resource.setLogicalId("Wait");
        resource.setResourceType(WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<AwsException> outcome = CompletableFuture.supplyAsync(() -> assertThrows(AwsException.class,
                    () -> wait.provision(resource, MAPPER.createObjectNode()
                            .put("Handle", BASE + "/" + bucket + "/signals?signature=owned")
                            .put("Count", 1).put("Timeout", 43200), context(ACCOUNT, REGION, null))), executor);
            try {
                assertTrue(scanned.await(5, TimeUnit.SECONDS));
                signals.cancel("parent");
                release.countDown();
                AwsException failure = outcome.get(5, TimeUnit.SECONDS);
                assertEquals("WaitConditionFailed", failure.getErrorCode());
                assertEquals("Resource creation cancelled", failure.getMessage());
                verify(listener).waitStarted();
                verify(listener).waitEnded();
            } finally {
                signals.cancel("parent");
                release.countDown();
            }
        }
    }

    @Test
    void anUnknownHandleTransportFailsConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> handles(waitProvider(), "unknown"));
    }

    private WaitConditionCfnProvisioner waitProvider() {
        when(endpoint.baseUrl(false)).thenReturn(BASE);
        when(endpoint.customResourceResponseBaseUrl()).thenReturn(BASE);
        return new WaitConditionCfnProvisioner(s3, MAPPER, endpoint, signals);
    }

    private WaitConditionHandleCfnProvisioner handles(WaitConditionCfnProvisioner wait, String transport) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudformation().waitConditionHandleTransport()).thenReturn(transport);
        return new WaitConditionHandleCfnProvisioner(s3, presigner, endpoint, wait, config);
    }

    private static StackResource handle() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Handle");
        resource.setResourceType(WaitConditionCfnProvisioner.HANDLE_TYPE);
        return resource;
    }

    private static ProvisionContext context(String account, String region, String priorId) {
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(account, region, "waits", STACK,
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), MAPPER, name -> "");
        return new ProvisionContext(engine, region, account, "waits", priorId);
    }
}
