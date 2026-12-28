package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::S3::BucketPolicy} whose {@code Bucket} names a bucket another account owns, which the global bucket
 * namespace lets a name reach. The direct calls on a bucket's policy are 405 for any account but the owner's, so a
 * stack, which acts for its own account, is refused the same: the owner's policy stays as it is.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class CloudFormationBucketPolicyOfAnotherAccountIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String EVERYTHING = allow("cloudformation:*", "s3:*");
    private static final String REFUSAL = "The specified method is not allowed against this resource.";

    private final String owner = "97" + account.substring(2);
    private final String theirBucket = "their-bucket-" + suffix;
    private final String ownBucket = "own-bucket-" + suffix;
    private S3Client theirs;
    private S3Client own;
    private String ownerPolicy;

    @BeforeEach
    void bothAccountsCanReachTheirBuckets() {
        theirs = clientOf(owner);
        own = clientOf(account);
        theirs.createBucket(request -> request.bucket(theirBucket));
        cleanup.register(() -> theirs.deleteBucket(request -> request.bucket(theirBucket)));
        // Who has the right to put the policy, but not the bucket, gets the 405; without the right it is a 403.
        ownerPolicy = document(owner, "Owner", theirBucket).replace("]}", ",{\"Effect\":\"Allow\",\"Principal\":"
                + "{\"AWS\":\"arn:aws:iam::" + account + ":root\"},\"Action\":\"s3:PutBucketPolicy\","
                + "\"Resource\":\"arn:aws:s3:::" + theirBucket + "\"}]}");
        theirs.putBucketPolicy(request -> request.bucket(theirBucket).policy(ownerPolicy));
    }

    @Test
    void aStackDoesNotWriteThePolicyOfAnotherAccountsBucket() {
        createAs(caller(EVERYTHING), template(theirBucket), null);

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(REFUSAL));
        assertEquals(ownerPolicy, policy(theirs, theirBucket));
    }

    @Test
    void anUpdateThatPointsAPolicyAtAnotherAccountsBucketIsRefused() {
        Map<String, String> caller = caller(EVERYTHING);
        deploy("CreateStack", caller, template("{\"Ref\":\"Bucket\"}"), "CREATE_COMPLETE");
        String before = policy(own, ownBucket);

        deploy("UpdateStack", caller, template(theirBucket), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(REFUSAL));
        assertEquals(ownerPolicy, policy(theirs, theirBucket));
        assertEquals(before, policy(own, ownBucket));
    }

    // Guard, passes without the refusal of a bucket that has a policy: who may not put one is refused for that.
    @Test
    void aCallerWhoMayNotPutAPolicyIsNotToldThatTheBucketHasOne() {
        own.createBucket(request -> request.bucket(ownBucket));
        cleanup.register(() -> own.deleteBucket(request -> request.bucket(ownBucket)));
        String before = document(account, "Owner", ownBucket);
        own.putBucketPolicy(request -> request.bucket(ownBucket).policy(before));

        createAs(caller(allow("cloudformation:*", "s3:GetBucketPolicy")), resource("AWS::S3::BucketPolicy",
                "\"Bucket\":\"" + ownBucket + "\",\"PolicyDocument\":" + document(account, "Stack", ownBucket)), null);

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("not authorized to perform: s3:PutBucketPolicy"));
        assertEquals(before, policy(own, ownBucket));
    }

    // Guard: a second policy for the bucket needs the right to put it as the first did, and its refusal leaves that.
    @Test
    void aSecondPolicyOfTheStackNeedsTheRightToPutIt() {
        String first = template("{\"Ref\":\"Bucket\"}");
        deploy("CreateStack", caller(EVERYTHING), first, "CREATE_COMPLETE");
        String before = policy(own, ownBucket);
        String second = "\"Second\":{\"Type\":\"AWS::S3::BucketPolicy\",\"DependsOn\":\"Resource\",\"Properties\":{"
                + "\"Bucket\":{\"Ref\":\"Bucket\"},\"PolicyDocument\":"
                + document(account, "Second", ownBucket) + "}},";

        deploy("UpdateStack", caller(allow("cloudformation:*", "s3:GetBucketPolicy")),
                first.replace("\"Resource\":{", second + "\"Resource\":{"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("not authorized to perform: s3:PutBucketPolicy"));
        assertEquals(before, policy(own, ownBucket));
    }

    @Test
    void aStackStillWritesAndClearsThePolicyOfItsOwnBucket() {
        Map<String, String> caller = caller(EVERYTHING);

        deploy("CreateStack", caller, template("{\"Ref\":\"Bucket\"}"), "CREATE_COMPLETE");
        assertThat(policy(own, ownBucket), containsString("Stack"));

        deleteStack(caller);
    }

    private S3Client clientOf(String ofAccount) {
        String name = EnforcementFixtures.uniqueName("s3-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, port(), auth(ofAccount, "iam"), name);
        EnforcementFixtures.putUserPolicy(port(), auth(ofAccount, "iam"), name, "inline", policyOf(allow("s3:*")));
        S3Client client = AwsTestClients.create(S3Client.builder().forcePathStyle(true), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1, baseUri);
        cleanup.register(client::close);
        return client;
    }

    private static String policy(S3Client client, String bucket) {
        return client.getBucketPolicy(request -> request.bucket(bucket)).policy();
    }

    private static String document(String principal, String sid, String bucket) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"" + sid + "\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + principal + ":root\"},\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"arn:aws:s3:::" + bucket + "/*\"}]}";
    }

    /** The stack's own bucket, and a policy on {@code policyBucket}, a bucket name or a reference as JSON. */
    private String template(String policyBucket) {
        String bucket = policyBucket.startsWith("{") ? policyBucket : "\"" + policyBucket + "\"";
        return "{\"Resources\":{"
                + "\"Bucket\":{\"Type\":\"AWS::S3::Bucket\",\"Properties\":{\"BucketName\":\"" + ownBucket + "\"}},"
                + "\"Resource\":{\"Type\":\"AWS::S3::BucketPolicy\",\"Properties\":{\"Bucket\":" + bucket + ","
                + "\"PolicyDocument\":" + document(account, "Stack", ownBucket) + "}}}}";
    }
}
