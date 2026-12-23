package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitState;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The bucket policy, ACL, Public Access Block and ownership controls are authorization inputs IAM and S3 read from the
 * stored bucket: a store that refuses the write must leave the value they evaluate unchanged, and the write takes the
 * bucket's monitor and checks the record it fetched is still the stored one, as the bucket's other writers do.
 */
class S3BucketPolicyCommitTest {

    private static final String ACCOUNT = "000000000001";
    private static final String OLD_POLICY = policy("Deny");
    private static final String NEW_POLICY = policy("Allow");
    private static final String OLD_ACL = acl("FULL_CONTROL");
    private static final String NEW_ACL = acl("READ");
    private static final String OLD_PAB = pab("true");
    private static final String NEW_PAB = pab("false");
    private static final String OLD_OWNERSHIP = ownership("BucketOwnerPreferred");
    private static final String NEW_OWNERSHIP = ownership("ObjectWriter");

    private AccountAwareStorageBackend<Bucket> buckets;
    private S3Service service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        RequestContext request = mock(RequestContext.class);
        when(request.getAccountId()).thenReturn(ACCOUNT);
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        buckets = spy(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT));
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT);
        service = new S3Service(buckets, objects, Path.of("s3-policy-commit-test"), true, true);
        service.createBucket("guarded", "us-east-1");
        service.putBucketPolicy("guarded", OLD_POLICY);
        // Before the ACL: a new bucket enforces its owner's ownership and takes no ACL until its controls allow one.
        service.putBucketOwnershipControls("guarded", OLD_OWNERSHIP);
        service.putBucketAcl("guarded", OLD_ACL, null, null, null, null, null, null);
        service.putPublicAccessBlock("guarded", OLD_PAB);
    }

    @Test
    void aRefusedPolicyWriteLeavesThePolicyIamEvaluates() {
        refuseWrites();

        assertThrows(IllegalStateException.class, () -> service.putBucketPolicy("guarded", NEW_POLICY));
        assertEquals(OLD_POLICY, service.findBucketPolicy("guarded").orElseThrow());
        assertThrows(IllegalStateException.class, () -> service.deleteBucketPolicy("guarded"));
        assertEquals(OLD_POLICY, service.findBucketPolicy("guarded").orElseThrow());
        assertEquals(OLD_POLICY, service.policyOfBucketOwnedBy("guarded", ACCOUNT).orElseThrow());

        allowWrites();
        service.putBucketPolicy("guarded", NEW_POLICY);
        assertEquals(NEW_POLICY, service.findBucketPolicy("guarded").orElseThrow());
    }

    @Test
    void aRefusedAclWriteLeavesTheAcl() {
        refuseWrites();

        assertThrows(IllegalStateException.class,
                () -> service.putBucketAcl("guarded", NEW_ACL, null, null, null, null, null, null));

        assertEquals(OLD_ACL, service.getBucketAcl("guarded"));
        allowWrites();
        service.putBucketAcl("guarded", NEW_ACL, null, null, null, null, null, null);
        assertEquals(NEW_ACL, service.getBucketAcl("guarded"));
    }

    @Test
    void aRefusedPublicAccessBlockWriteLeavesTheBlock() {
        refuseWrites();

        assertThrows(IllegalStateException.class, () -> service.putPublicAccessBlock("guarded", NEW_PAB));
        assertEquals(OLD_PAB, service.getPublicAccessBlock("guarded"));
        assertThrows(IllegalStateException.class, () -> service.deletePublicAccessBlock("guarded"));
        assertEquals(OLD_PAB, service.getPublicAccessBlock("guarded"));
    }

    @Test
    void aRefusedOwnershipControlsWriteLeavesTheControls() {
        refuseWrites();

        assertThrows(IllegalStateException.class,
                () -> service.putBucketOwnershipControls("guarded", NEW_OWNERSHIP));
        assertEquals(OLD_OWNERSHIP, service.getBucketOwnershipControls("guarded"));
        assertThrows(IllegalStateException.class, () -> service.deleteBucketOwnershipControls("guarded"));
        assertEquals(OLD_OWNERSHIP, service.getBucketOwnershipControls("guarded"));
    }

    @Test
    void aPolicyWriteDoesNotWriteAReplacedBucketOverItsSuccessor() throws Exception {
        replaceWhileAWriteWaits(() -> service.putBucketPolicy("guarded", NEW_POLICY));

        assertEquals(Optional.empty(), service.findBucketPolicy("guarded"));
    }

    @Test
    void anAclWriteDoesNotWriteAReplacedBucketOverItsSuccessor() throws Exception {
        replaceWhileAWriteWaits(() -> service.putBucketAcl("guarded", NEW_ACL, null, null, null, null, null, null));

        assertEquals(null, buckets.get("guarded").orElseThrow().getAcl());
    }

    @Test
    void aPublicAccessBlockWriteDoesNotWriteAReplacedBucketOverItsSuccessor() throws Exception {
        replaceWhileAWriteWaits(() -> service.putPublicAccessBlock("guarded", NEW_PAB));

        assertEquals(null, buckets.get("guarded").orElseThrow().getPublicAccessBlockConfiguration());
    }

    /**
     * Holds the old bucket's monitor so the write blocks on it after fetching the old bucket, deletes the bucket and
     * creates it again, then lets the write go on: it must fail with NoSuchBucket and leave the successor as created.
     */
    // A bucket policy may name a role or a user by its unique ID, which the evaluator binds the statement to, as it
    // may name one by ARN. A name is no principal, and an ID is none as a bare Principal string.
    @Test
    void aPolicyNamingAPrincipalByItsUniqueIdIsStored() {
        for (String id : new String[] {"AROAEXAMPLEROLEID", "AIDAEXAMPLEUSERID"}) {
            String policy = principalPolicy("{\"AWS\":\"" + id + "\"}");

            service.putBucketPolicy("guarded", policy);

            assertEquals(policy, service.findBucketPolicy("guarded").orElseThrow());
        }
    }

    @Test
    void aPolicyNamingAPrincipalByANameOrABareIdIsRefused() {
        AwsException name = assertThrows(AwsException.class,
                () -> service.putBucketPolicy("guarded", principalPolicy("{\"AWS\":\"bob\"}")));
        AwsException bare = assertThrows(AwsException.class,
                () -> service.putBucketPolicy("guarded", principalPolicy("\"AROAEXAMPLEROLEID\"")));

        assertEquals("MalformedPolicy", name.getErrorCode());
        assertEquals("Invalid principal in policy", name.getMessage());
        assertEquals("MalformedPolicy", bare.getErrorCode());
        assertEquals(OLD_POLICY, service.findBucketPolicy("guarded").orElseThrow());
    }

    private static String principalPolicy(String principal) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal
                + ",\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::guarded/*\"}]}";
    }

    private void replaceWhileAWriteWaits(Runnable write) throws Exception {
        Bucket old = buckets.get("guarded").orElseThrow();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AtomicReference<Thread> writer = new AtomicReference<>();
            Future<?> pending;
            synchronized (old) {
                pending = executor.submit(() -> {
                    writer.set(Thread.currentThread());
                    write.run();
                });
                while (writer.get() == null) {
                    Thread.onSpinWait();
                }
                awaitState(writer.get(), Set.of(Thread.State.BLOCKED), Duration.ofSeconds(5), "the write");
                service.deleteBucket("guarded");
                service.createBucket("guarded", "us-east-1");
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
            assertEquals("NoSuchBucket", assertInstanceOf(AwsException.class, failure.getCause()).getErrorCode());
        } finally {
            executor.shutdownNow();
        }
    }

    private void refuseWrites() {
        doThrow(new IllegalStateException("the bucket store refused the write")).when(buckets).put(any(), any());
        doThrow(new IllegalStateException("the bucket store refused the write")).when(buckets)
                .putForAccount(any(), any(), any());
    }

    private void allowWrites() {
        doCallRealMethod().when(buckets).put(any(), any());
        doCallRealMethod().when(buckets).putForAccount(any(), any(), any());
    }

    private static String policy(String effect) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect
                + "\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"},\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"arn:aws:s3:::guarded/*\"}]}";
    }

    private static String acl(String permission) {
        return "<AccessControlPolicy><Owner><ID>" + ACCOUNT + "</ID></Owner><AccessControlList><Grant>"
                + "<Grantee xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"CanonicalUser\">"
                + "<ID>" + ACCOUNT + "</ID></Grantee><Permission>" + permission + "</Permission></Grant>"
                + "</AccessControlList></AccessControlPolicy>";
    }

    private static String pab(String blocked) {
        return "<PublicAccessBlockConfiguration><BlockPublicAcls>" + blocked + "</BlockPublicAcls>"
                + "<IgnorePublicAcls>" + blocked + "</IgnorePublicAcls><BlockPublicPolicy>" + blocked
                + "</BlockPublicPolicy><RestrictPublicBuckets>" + blocked + "</RestrictPublicBuckets>"
                + "</PublicAccessBlockConfiguration>";
    }

    private static String ownership(String value) {
        return "<OwnershipControls><Rule><ObjectOwnership>" + value + "</ObjectOwnership></Rule></OwnershipControls>";
    }
}
