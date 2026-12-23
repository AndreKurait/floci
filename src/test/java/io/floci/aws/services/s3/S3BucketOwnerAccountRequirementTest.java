package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What work Floci does for an account asks of a bucket another account owns, through the global bucket namespace:
 * the direct calls on its policy are 405 for any other account once S3 or IAM enforcement is on
 * ({@code S3BucketPolicyEnforcementIntegrationTest}), and so is the same work for a stack.
 */
class S3BucketOwnerAccountRequirementTest {

    private static final String OWNER = "000000000001";
    private static final String OTHER = "000000000002";
    private static final String BUCKET = "owned-bucket";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + OTHER + ":root\"},\"Action\":\"s3:GetObject\","
            + "\"Resource\":\"arn:aws:s3:::" + BUCKET + "/*\"}]}";

    private final AtomicReference<String> caller = new AtomicReference<>(OWNER);

    @ParameterizedTest
    @CsvSource({"true,false,PutBucketPolicy", "false,true,PutBucketPolicy", "true,true,PutBucketPolicy",
            "true,false,DeleteBucketPolicy", "false,true,DeleteBucketPolicy", "true,true,DeleteBucketPolicy"})
    void anotherAccountsBucketIsRefusedAsTheDirectCallRefusesIt(boolean enforceAuth, boolean enforceIam,
                                                                 String operation) {
        S3Service service = serviceWithTheBucketOfTheOwner(enforceAuth, enforceIam, true);
        caller.set(OTHER);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.requireBucketOwnedByRequestAccount(BUCKET, operation));

        assertEquals("MethodNotAllowed", refused.getErrorCode());
        assertEquals(405, refused.getHttpStatus());
        assertEquals("The specified method is not allowed against this resource.", refused.getMessage());
    }

    @Test
    void theOwnersAccountIsNotRefused() {
        S3Service service = serviceWithTheBucketOfTheOwner(true, true, true);

        assertDoesNotThrow(() -> service.requireBucketOwnedByRequestAccount(BUCKET, "PutBucketPolicy"));
        assertDoesNotThrow(() -> service.requireBucketOwnedByRequestAccount(BUCKET, "DeleteBucketPolicy"));
    }

    @Test
    void withoutEnforcementTheDirectCallDoesNotRefuseAndNeitherDoesThis() {
        S3Service service = serviceWithTheBucketOfTheOwner(false, false, true);
        caller.set(OTHER);

        assertDoesNotThrow(() -> service.requireBucketOwnedByRequestAccount(BUCKET, "PutBucketPolicy"));
        assertDoesNotThrow(() -> service.putBucketPolicy(BUCKET, POLICY));
        assertDoesNotThrow(() -> service.requireBucketOwnedByRequestAccount(BUCKET, "DeleteBucketPolicy"));
    }

    @Test
    void aBucketThatDoesNotExistIsLeftToTheCallToAnswer() {
        S3Service service = serviceWithTheBucketOfTheOwner(true, true, true);
        caller.set(OTHER);

        assertDoesNotThrow(() -> service.requireBucketOwnedByRequestAccount("no-such-bucket", "PutBucketPolicy"));
        AwsException missing = assertThrows(AwsException.class,
                () -> service.putBucketPolicy("no-such-bucket", POLICY));
        assertEquals("NoSuchBucket", missing.getErrorCode());
    }

    @Test
    void withoutTheGlobalNamespaceAnotherAccountNeverSeesTheBucket() {
        S3Service service = serviceWithTheBucketOfTheOwner(true, true, false);
        caller.set(OTHER);

        assertDoesNotThrow(() -> service.requireBucketOwnedByRequestAccount(BUCKET, "PutBucketPolicy"));
        AwsException missing = assertThrows(AwsException.class, () -> service.putBucketPolicy(BUCKET, POLICY));
        assertEquals("NoSuchBucket", missing.getErrorCode());
    }

    private S3Service serviceWithTheBucketOfTheOwner(boolean enforceAuth, boolean enforceIam,
                                                     boolean globalBucketNamespace) {
        Instance<RequestContext> context = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, OWNER);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, OWNER);
        S3Service service = new S3Service(buckets, objects, Path.of("s3-owner-account-requirement-test"), true,
                enforceAuth, enforceIam, globalBucketNamespace);
        caller.set(OWNER);
        service.createBucket(BUCKET, "us-east-1");
        return service;
    }

    @SuppressWarnings("unchecked")
    private Instance<RequestContext> mutableContext() {
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(invocation -> caller.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(requestContext);
        return instance;
    }
}
