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

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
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

    private static List<Tag> list(Map<String, String> tags) {
        return tags.entrySet().stream().map(entry -> {
            Tag tag = new Tag();
            tag.setKey(entry.getKey());
            tag.setValue(entry.getValue());
            return tag;
        }).toList();
    }

    private TagResourceRequest tagRequest(String resourceId, Map<String, String> added) {
        TagResourceRequest request = new TagResourceRequest();
        request.setResourceId(resourceId);
        request.setTags(list(added));
        return request;
    }

    @Test
    void aRefusedFileSystemTagWriteLeavesTheTagsIamReads() {
        CreateFileSystemRequest create = new CreateFileSystemRequest();
        create.setTags(list(tags()));
        FileSystem fs = service.createFileSystem(create, REGION);
        String id = fs.getFileSystemId();
        String arn = fs.getFileSystemArn();
        for (boolean older : new boolean[] {false, true}) { // CreateTags and DeleteTags, or TagResource and UntagResource
            assertRefusedWritesLeaveTags(refusals(fileSystems), tags -> {
                if (older) {
                    CreateTagsRequest request = new CreateTagsRequest();
                    request.setTags(list(tags));
                    service.createTags(REGION, id, request);
                } else {
                    service.tagResource(REGION, tagRequest(id, tags));
                }
            }, keys -> {
                if (older) {
                    DeleteTagsRequest request = new DeleteTagsRequest();
                    request.setTagKeys(keys);
                    service.deleteTags(REGION, id, request);
                } else {
                    service.untagResource(REGION, id, keys);
                }
            }, () -> service.storedTags(ACCOUNT, REGION, id, arn));
            service.untagResource(REGION, id, List.of("env", "team"));
            service.tagResource(REGION, tagRequest(id, tags()));
        }
    }

    @Test
    void aRefusedAccessPointTagWriteLeavesTheTagsIamReads() {
        String fileSystemId = service.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        CreateAccessPointRequest create = new CreateAccessPointRequest();
        create.setFileSystemId(fileSystemId);
        create.setTags(list(tags()));
        AccessPointDescription accessPoint = service.createAccessPoint(REGION, create);
        String id = accessPoint.getAccessPointId();
        String arn = accessPoint.getAccessPointArn();

        assertRefusedWritesLeaveTags(refusals(accessPoints), tags -> service.tagResource(REGION, tagRequest(id, tags)),
                keys -> service.untagResource(REGION, id, keys), () -> service.storedTags(ACCOUNT, REGION, id, arn));
    }
}
