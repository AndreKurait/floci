package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.model.Stage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Stage tags are an authorization input: a store that refuses a stage's tag write must leave the next authorization
 * the tags the store holds. A stage is read from the store as a new object every time (it is held as a JSON row), so
 * a tag change made on a stage that was read never reaches another reader before the write is stored; these tests
 * pin that, so a change to a shared live stage cannot reintroduce the exposure.
 */
class ApiGatewayStageTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
    private ApiGatewayService service;
    private String api;
    private String arn;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation ->
                stores.computeIfAbsent(invocation.getArgument(1, String.class),
                        ignored -> spy(AccountAwareStorageBackend.inMemory(ACCOUNT))));
        service = new ApiGatewayService(storageFactory,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(TlsCertificateManager.class),
                new RegionResolver(REGION, ACCOUNT));
        api = service.createRestApi(REGION, Map.of("name", "tagged")).getId();
        service.createStage(REGION, api, Map.of("stageName", "prod", "deploymentId", "d1", "tags", tags()));
        arn = "arn:aws:apigateway:" + REGION + "::/restapis/" + api + "/stages/prod";
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds() {
        assertRefusedWritesLeaveTags(refusals(stores.get(ApiGatewayStageDocumentationStore.FILE)), tags -> service.tagStage(REGION, api, "prod", tags),
                keys -> service.untagStage(REGION, api, "prod", keys), () -> service.storedTags(arn),
                () -> service.getStageTags(REGION, api, "prod"));
    }

    @Test
    void aStageAReaderTookIsNotChangedByALaterWrite() {
        Stage before = service.getStage(REGION, api, "prod");

        service.tagStage(REGION, api, "prod", Map.of("env", "dev"));

        assertEquals(tags(), before.getTags());
        assertEquals(Map.of("owner", "platform", "env", "dev"), service.storedTags(arn));
    }
}
