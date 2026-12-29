package io.floci.aws.services.athena;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.CreateWorkGroupRequest;
import io.floci.aws.services.athena.model.WorkGroup;
import io.floci.aws.services.athena.model.WorkGroupTag;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.RefusingStore;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The tags of a workgroup are an authorization input IAM reads from the stored workgroup: a store that refuses a tag
 * write must leave the tags it reads unchanged.
 */
class AthenaTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ARN = "arn:aws:athena:" + REGION + ":" + ACCOUNT + ":workgroup/guarded";

    @Test
    void aRefusedWorkGroupTagOrUntagWriteLeavesTheTagsIamReads() {
        RefusingStore<WorkGroup> workGroups = new RefusingStore<>();
        StorageFactory factory = mock(StorageFactory.class);
        doAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT))
                .when(factory).create(anyString(), anyString(), any());
        doReturn(new AccountAwareStorageBackend<>(workGroups, null, ACCOUNT))
                .when(factory).create(eq("athena"), eq("workgroups.json"), any());
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().athena().mock()).thenReturn(false);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(ACCOUNT);
        AthenaService athena = new AthenaService(factory, mock(FlociDuckClient.class), mock(GlueService.class),
                mock(S3Service.class), config, mock(Vertx.class), mock(GlueViewDdlBuilder.class), resolver,
                mock(AthenaIcebergStatements.class), mock(IamEnforcementFilter.class),
                mock(AthenaPreparedStatements.class), mock(IamConditionContextResolver.class));
        CreateWorkGroupRequest request = new CreateWorkGroupRequest();
        request.setName("guarded");
        request.setTags(List.of(new WorkGroupTag("owner", "platform"), new WorkGroupTag("env", "prod")));
        athena.createWorkGroup(request, REGION);
        assertRefusedWritesLeaveTags(workGroups::refuse, tags -> athena.tagResource(ARN, tags.entrySet().stream()
                        .map(tag -> new WorkGroupTag(tag.getKey(), tag.getValue())).toList()),
                keys -> athena.untagResource(ARN, keys), () -> athena.storedTags(ARN));
    }
}
