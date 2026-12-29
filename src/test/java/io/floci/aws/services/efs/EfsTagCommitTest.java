package io.floci.aws.services.efs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.CreateAccessPointRequest;
import io.floci.aws.services.efs.model.CreateFileSystemRequest;
import io.floci.aws.services.efs.model.CreateTagsRequest;
import io.floci.aws.services.efs.model.DeleteTagsRequest;
import io.floci.aws.services.efs.model.FileSystem;
import io.floci.aws.services.efs.model.Tag;
import io.floci.aws.services.efs.model.TagResourceRequest;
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

/**
 * The tags of a file system and of an access point are authorization inputs IAM reads from the stored resource: a store
 * that refuses a tag write must leave the tags it reads unchanged. The tag writers changed the stored list in place.
 */
class EfsTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private AccountAwareStorageBackend<FileSystem> fileSystems;
    private AccountAwareStorageBackend<AccessPointDescription> accessPoints;
    private EfsService service;

    @BeforeEach
    void setUp() {
        fileSystems = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        accessPoints = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new EfsService(new InMemoryStorageFactory(ACCOUNT).withStore("efs-filesystems.json", fileSystems)
                .withStore("efs-accesspoints.json", accessPoints), new RegionResolver(REGION, ACCOUNT),
                mock(Ec2Service.class), mock(EfsFileSystemKeys.class));
    }

    private static Tag tag(String key, String value) {
        Tag tag = new Tag();
        tag.setKey(key);
        tag.setValue(value);
        return tag;
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }

    private TagResourceRequest tagRequest(String resourceId, Tag... added) {
        TagResourceRequest request = new TagResourceRequest();
        request.setResourceId(resourceId);
        request.setTags(List.of(added));
        return request;
    }

    @Test
    void aRefusedFileSystemTagWriteLeavesTheTagsIamReads() {
        CreateFileSystemRequest create = new CreateFileSystemRequest();
        create.setTags(List.of(tag("owner", "platform"), tag("env", "prod")));
        FileSystem fs = service.createFileSystem(create, REGION);
        String id = fs.getFileSystemId();
        String arn = fs.getFileSystemArn();
        doThrow(new IllegalStateException("the store refused the write")).when(fileSystems).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(REGION, tagRequest(id, tag("env", "dev"), tag("extra", "x"))));
        assertEquals(tags(), service.storedTags(ACCOUNT, REGION, id, arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(REGION, id, List.of("owner", "env")));
        assertEquals(tags(), service.storedTags(ACCOUNT, REGION, id, arn));
        CreateTagsRequest createTags = new CreateTagsRequest();
        createTags.setTags(List.of(tag("env", "dev")));
        assertThrows(IllegalStateException.class, () -> service.createTags(REGION, id, createTags));
        assertEquals(tags(), service.storedTags(ACCOUNT, REGION, id, arn));
        DeleteTagsRequest deleteTags = new DeleteTagsRequest();
        deleteTags.setTagKeys(List.of("owner"));
        assertThrows(IllegalStateException.class, () -> service.deleteTags(REGION, id, deleteTags));
        assertEquals(tags(), service.storedTags(ACCOUNT, REGION, id, arn));

        doCallRealMethod().when(fileSystems).put(any(), any());
        service.untagResource(REGION, id, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.storedTags(ACCOUNT, REGION, id, arn));
    }

    @Test
    void aRefusedAccessPointTagWriteLeavesTheTagsIamReads() {
        String fileSystemId = service.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        CreateAccessPointRequest create = new CreateAccessPointRequest();
        create.setFileSystemId(fileSystemId);
        create.setTags(List.of(tag("owner", "platform"), tag("env", "prod")));
        AccessPointDescription accessPoint = service.createAccessPoint(REGION, create);
        String id = accessPoint.getAccessPointId();
        String arn = accessPoint.getAccessPointArn();
        doThrow(new IllegalStateException("the store refused the write")).when(accessPoints).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(REGION, tagRequest(id, tag("env", "dev"))));
        assertEquals(tags(), service.storedTags(ACCOUNT, REGION, id, arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(REGION, id, List.of("owner")));
        assertEquals(tags(), service.storedTags(ACCOUNT, REGION, id, arn));
    }
}
