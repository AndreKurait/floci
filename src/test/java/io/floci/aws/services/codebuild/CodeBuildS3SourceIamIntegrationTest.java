package io.floci.aws.services.codebuild;

import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A build reads its source from S3 as the project's service role, in the project's own account: "CodeBuild uses the
 * service role for all operations that are performed on your behalf", and the policy the user guide gives that role
 * has {@code s3:GetObject} for a source ("Allow CodeBuild to interact with other AWS services", AWS CodeBuild User
 * Guide). The build runs on a thread of its own, which carries no request, so the account of the project has to
 * be named for the bucket to be looked up in it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeBuildS3SourceIamIntegrationTest extends CodeBuildS3SourceTestSupport {
    private static final String ACCOUNT = "527381964205";
    private static final String DEFAULT_ACCOUNT = "000000000000";

    @Test
    void aRoleThatMayReadTheSourceBuildsFromIt() throws IOException {
        String bucket = bucketHoldingSource(ACCOUNT, null);
        String role = role(ACCOUNT, CODEBUILD_TRUST, allow("arn:aws:s3:::" + bucket + "/*", "s3:GetObject"));

        assertRead(project(ACCOUNT, role, bucket));
    }

    @Test
    void aRoleThatMayNotReadTheSourceIsRefusedWhateverBuildspecTheProjectHolds() {
        String bucket = bucketHoldingSource(ACCOUNT, null);
        String role = role(ACCOUNT, CODEBUILD_TRUST, allow("arn:aws:s3:::" + bucket + "/*", "s3:PutObject"));

        assertRefused(project(ACCOUNT, role, bucket), "s3:GetObject");
    }

    @Test
    void aRoleThatMayReadOnlyAnotherBucketIsRefused() {
        String bucket = bucketHoldingSource(ACCOUNT, null);
        String other = client().bucket(ACCOUNT, REGION, "cb-other-");
        String role = role(ACCOUNT, CODEBUILD_TRUST, allow("arn:aws:s3:::" + other + "/*", "s3:GetObject"));

        assertRefused(project(ACCOUNT, role, bucket), "s3:GetObject");
    }

    @Test
    void aDenyOnTheSourceHolds() {
        String bucket = bucketHoldingSource(ACCOUNT, null);
        String resource = "arn:aws:s3:::" + bucket + "/*";
        String role = role(ACCOUNT, CODEBUILD_TRUST, policy(List.of(
                Map.of("Effect", "Allow", "Action", "s3:*", "Resource", resource),
                Map.of("Effect", "Deny", "Action", "s3:GetObject", "Resource", resource))));

        assertRefused(project(ACCOUNT, role, bucket), "s3:GetObject");
    }

    @Test
    void theBucketPolicyDecidesBesideTheRolesOwn() {
        String bucket = bucketHoldingSource(ACCOUNT, null);
        String resource = "arn:aws:s3:::" + bucket + "/*";
        String role = role(ACCOUNT, CODEBUILD_TRUST, allow(resource, "s3:GetObject"));
        client().setBucketPolicy(ACCOUNT, bucket, policy(List.of(Map.of("Effect", "Deny", "Principal", "*",
                "Action", "s3:GetObject", "Resource", resource))));

        assertRefused(project(ACCOUNT, role, bucket), "s3:GetObject");
    }

    @Test
    void aServiceRoleThatCodeBuildDoesNotTrustIsRefused() {
        String bucket = bucketHoldingSource(ACCOUNT, null);
        String role = role(ACCOUNT, CODEBUILD_TRUST.replace("codebuild", "lambda"),
                allow("arn:aws:s3:::" + bucket + "/*", "s3:GetObject"));

        assertRefused(project(ACCOUNT, role, bucket), "does not trust codebuild.amazonaws.com");
    }

    @Test
    void aProjectWithoutAServiceRoleIsRefused() {
        String bucket = bucketHoldingSource(ACCOUNT, null);

        assertRefused(project(ACCOUNT, null, bucket), "s3:GetObject");
    }

    @Test
    void aSourceInTheDefaultAccountIsNotReadForAProjectOfAnotherAccount() throws IOException {
        String bucket = bucketHoldingSource(DEFAULT_ACCOUNT, null);
        String role = role(ACCOUNT, CODEBUILD_TRUST, allow("arn:aws:s3:::" + bucket + "/*", "s3:GetObject"));

        assertEquals(BUILDSPEC, read(project(ACCOUNT, role, bucket)));

        assertFalse(Files.exists(sourceDirectory.resolve("data.txt")), "the project read the default account's bucket");
    }

    @Test
    void anObjectEncryptedWithAKmsKeyNeedsTheKeyToo() throws IOException {
        String key = client().customerManagedKey(ACCOUNT);
        String bucket = bucketHoldingSource(ACCOUNT, key);
        String resource = "arn:aws:s3:::" + bucket + "/*";

        assertRefused(project(ACCOUNT, role(ACCOUNT, CODEBUILD_TRUST, allow(resource, "s3:GetObject")), bucket),
                "kms:Decrypt");

        assertRead(project(ACCOUNT, role(ACCOUNT, CODEBUILD_TRUST, policy(List.of(
                Map.of("Effect", "Allow", "Action", "s3:GetObject", "Resource", resource),
                Map.of("Effect", "Allow", "Action", "kms:Decrypt", "Resource", key)))), bucket));
    }
}
