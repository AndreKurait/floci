package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.model.Stage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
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
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");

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
        service.createStage(REGION, api, Map.of("stageName", "prod", "deploymentId", "d1", "tags", SEED));
        arn = "arn:aws:apigateway:" + REGION + "::/restapis/" + api + "/stages/prod";
    }

    /** Makes the store of stage rows refuse every write from now on. */
    @SuppressWarnings("unchecked")
    private void refuseStageWrites() {
        AccountAwareStorageBackend<Object> rows =
                (AccountAwareStorageBackend<Object>) stores.get(ApiGatewayStageDocumentationStore.FILE);
        doThrow(new IllegalStateException("the stage store refused the write")).when(rows).putAllAtomically(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(boolean viaStoredTags) {
        refuseStageWrites();

        assertThrows(IllegalStateException.class,
                () -> service.tagStage(REGION, api, "prod", Map.of("env", "dev", "extra", "x")));

        assertEquals(SEED, viaStoredTags ? service.storedTags(arn) : service.getStageTags(REGION, api, "prod"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(boolean viaStoredTags) {
        refuseStageWrites();

        assertThrows(IllegalStateException.class,
                () -> service.untagStage(REGION, api, "prod", List.of("env", "team")));

        assertEquals(SEED, viaStoredTags ? service.storedTags(arn) : service.getStageTags(REGION, api, "prod"));
    }

    @Test
    void aStageAReaderTookIsNotChangedByALaterWrite() {
        Stage before = service.getStage(REGION, api, "prod");

        service.tagStage(REGION, api, "prod", Map.of("env", "dev"));

        assertEquals(SEED, before.getTags());
        assertEquals(Map.of("env", "dev", "team", "blue"), service.storedTags(arn));
    }
}
