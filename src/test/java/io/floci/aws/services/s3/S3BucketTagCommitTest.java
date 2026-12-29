package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Tags are an authorization input, read by the IAM stored-tag path while ABAC is enabled: a store that refuses a bucket
 * tag write must leave readers the stored tags, in the caller's own account and in the account an ARN names.
 */
class S3BucketTagCommitTest {

    private static final String ACCOUNT_A = "000000000001";
    private static final String ACCOUNT_B = "000000000002";
    private static final String ARN = "arn:aws:s3:::tagged";

    private final ThreadLocal<String> caller = ThreadLocal.withInitial(() -> ACCOUNT_A);
    private AccountAwareStorageBackend<Bucket> buckets;
    private S3Service service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        RequestContext request = mock(RequestContext.class);
        when(request.getAccountId()).thenAnswer(invocation -> caller.get());
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        buckets = spy(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT_A));
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT_A);
        service = new S3Service(buckets, objects, Path.of("s3-tag-commit-test"), true, true);
    }

    @Test
    void aRefusedTagWriteInTheCallersAccountLeavesTheStoredTags() {
        service.createBucket("tagged", "us-east-1");
        service.putBucketTagging("tagged", tags());
        service.putBucketAbac("tagged", "Enabled");
        doThrow(new IllegalStateException("the bucket store refused the write")).when(buckets).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.putBucketTagging("tagged", Map.of("env", "dev")));
        assertEquals(tags(), service.storedTags(ARN));

        assertRefusedWritesLeaveTags(refusals(buckets),
                tags -> service.mergeBucketTaggingForAccount(null, "tagged", tags),
                keys -> service.removeBucketTagsForAccount(null, "tagged", keys),
                () -> service.storedTags(ARN), () -> service.getBucketTagging("tagged"));
    }

    @Test
    void aRefusedTagWriteInTheAccountAnArnNamesLeavesTheStoredTags() {
        caller.set(ACCOUNT_B);
        service.createBucket("tagged", "us-east-1");
        service.putBucketTagging("tagged", tags());
        service.putBucketAbac("tagged", "Enabled");
        caller.set(ACCOUNT_A);

        assertRefusedWritesLeaveTags(refuse -> {
            (refuse ? doThrow(new IllegalStateException("the bucket store refused the write")) : doCallRealMethod())
                    .when(buckets).putForAccount(eq(ACCOUNT_B), any(), any());
        }, tags -> service.mergeBucketTaggingForAccount(ACCOUNT_B, "tagged", tags),
                keys -> service.removeBucketTagsForAccount(ACCOUNT_B, "tagged", keys),
                () -> service.storedTags(ARN), () -> service.getBucketTaggingForAccount(ACCOUNT_B, "tagged"));
    }

    /** A tag set a caller hands over is copied, so the caller changing it later does not change the bucket's tags. */
    @Test
    void theTagMapACallerHandsOverIsNotTheOneTheBucketKeeps() {
        service.createBucket("tagged", "us-east-1");
        Map<String, String> handed = tags();
        service.putBucketTagging("tagged", handed);

        handed.put("owner", "someone-else");

        assertEquals(tags(), service.getBucketTagging("tagged"));
    }
}
