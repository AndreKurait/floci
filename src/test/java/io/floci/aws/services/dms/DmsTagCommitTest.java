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
import java.util.List;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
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

        assertRefusedWritesLeaveTags(refusals(stores.toArray(AccountAwareStorageBackend[]::new)), tags -> {
            ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
            ArrayNode added = request.putArray("Tags");
            tags.forEach((key, value) -> added.addObject().put("Key", key).put("Value", value));
            service.addTagsToResource(request, REGION);
        }, keys -> {
            ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
            keys.forEach(request.putArray("TagKeys")::add);
            service.removeTagsFromResource(request, REGION);
        }, () -> service.storedTags(arn));
    }
}
