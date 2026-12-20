package io.floci.aws.services.connect;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.connect.model.ConnectInstance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class ConnectTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private AccountAwareStorageBackend<ConnectInstance> instances;
    private ConnectService service;
    private String arn;

    @BeforeEach
    void setUp() {
        instances = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new ConnectService(new InMemoryStorageFactory(ACCOUNT).withStore("connect-instances.json", instances),
                new RegionResolver(REGION, ACCOUNT), mock(IamService.class));
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        arn = service.createInstance("CONNECT_MANAGED", "tagged", null, true, false, tags, REGION).getArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        refuseWrites();

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev", "extra", "x")));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTags(REGION, arn));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        refuseWrites();

        assertThrows(IllegalStateException.class, () -> service.untagResource(REGION, arn, List.of("owner", "env")));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTags(REGION, arn));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuseWrites();
        assertThrows(IllegalStateException.class, () -> service.tagResource(REGION, arn, Map.of("env", "dev")));
        doCallRealMethod().when(instances).put(any(), any());

        service.untagResource(REGION, arn, List.of("owner"));

        assertEquals(Map.of("env", "prod"), service.listTags(REGION, arn));
    }

    private void refuseWrites() {
        doThrow(new IllegalStateException("the instance store refused the write")).when(instances).put(any(), any());
    }
}
