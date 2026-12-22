package io.floci.aws.services.dms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The tags of a DMS resource are an authorization input IAM reads from the stored resource: a store that refuses a tag
 * write must leave the tags it reads unchanged.
 */
class DmsTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final List<AccountAwareStorageBackend<?>> stores = new ArrayList<>();
    private DmsService service;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(eq("dms"), anyString(), any(TypeReference.class))).thenAnswer(invocation -> {
            AccountAwareStorageBackend<?> store = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
            stores.add(store);
            return store;
        });
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        when(regionResolver.buildArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                "arn:aws:" + invocation.getArgument(0) + ":" + invocation.getArgument(1) + ":" + ACCOUNT + ":"
                        + invocation.getArgument(2));
        service = new DmsService(storageFactory, mock(Ec2Service.class), regionResolver,
                new DmsTaskRunner(List::of, Runnable::run));
    }

    @Test
    void aRefusedEndpointTagOrUntagWriteLeavesTheTagsIamReads() {
        ObjectNode endpoint = MAPPER.createObjectNode().put("EndpointIdentifier", "src")
                .put("EndpointType", "source").put("EngineName", "mysql");
        ArrayNode created = endpoint.putArray("Tags");
        created.addObject().put("Key", "owner").put("Value", "platform");
        created.addObject().put("Key", "env").put("Value", "prod");
        String arn = service.createEndpoint(endpoint, REGION).getAttributes().path("EndpointArn").asString();
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        assertEquals(tags, service.storedTags(arn));
        stores.forEach(store -> doThrow(new IllegalStateException("the store refused the write"))
                .when(store).put(any(), any()));

        ObjectNode add = MAPPER.createObjectNode().put("ResourceArn", arn);
        add.putArray("Tags").addObject().put("Key", "env").put("Value", "dev");
        assertThrows(IllegalStateException.class, () -> service.addTagsToResource(add, REGION));
        assertEquals(tags, service.storedTags(arn));
        ObjectNode remove = MAPPER.createObjectNode().put("ResourceArn", arn);
        ArrayNode keys = remove.putArray("TagKeys");
        keys.add("owner");
        keys.add("env");
        assertThrows(IllegalStateException.class, () -> service.removeTagsFromResource(remove, REGION));
        assertEquals(tags, service.storedTags(arn));

        stores.forEach(store -> doCallRealMethod().when(store).put(any(), any()));
        ObjectNode removeOwner = MAPPER.createObjectNode().put("ResourceArn", arn);
        removeOwner.putArray("TagKeys").add("owner");
        service.removeTagsFromResource(removeOwner, REGION);
        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }
}
