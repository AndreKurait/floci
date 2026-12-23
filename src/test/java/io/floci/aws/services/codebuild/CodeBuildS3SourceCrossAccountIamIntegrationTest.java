package io.floci.aws.services.codebuild;

import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;

/**
 * A build whose source is an object of another account's bucket is read as the service role there too: the role's
 * policies allow it, and so does the bucket's, as they do for the same request made by the role directly. A bucket
 * name resolves across accounts here, so what keeps the build from the object is the decision, not the account its
 * name is looked up in.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CodeBuildS3SourceCrossAccountIamIntegrationTest extends CodeBuildS3SourceTestSupport {
    private static final String ACCOUNT = "527381964206";
    private static final String OTHER_ACCOUNT = "527381964207";

    @Test
    void anotherAccountsSourceNeedsItsBucketPolicyAndTheRolesOwn() throws IOException {
        String bucket = bucketHoldingSource(OTHER_ACCOUNT, null);
        String resource = "arn:aws:s3:::" + bucket + "/*";
        String role = role(ACCOUNT, CODEBUILD_TRUST, allow(resource, "s3:GetObject"));
        String noPolicy = role(ACCOUNT, CODEBUILD_TRUST, allow(resource, "s3:PutObject"));

        assertRefused(project(ACCOUNT, role, bucket), "s3:GetObject");

        client().setBucketPolicy(OTHER_ACCOUNT, bucket, policy(List.of(Map.of("Effect", "Allow",
                "Principal", Map.of("AWS", role), "Action", "s3:GetObject", "Resource", resource))));

        assertRead(project(ACCOUNT, role, bucket));
        assertRefused(project(ACCOUNT, noPolicy, bucket), "s3:GetObject");
    }

    @Test
    void aBucketPolicyAloneDoesNotLetARoleOfAnotherAccountRead() {
        String bucket = bucketHoldingSource(OTHER_ACCOUNT, null);
        String resource = "arn:aws:s3:::" + bucket + "/*";
        String role = role(ACCOUNT, CODEBUILD_TRUST, allow(resource, "s3:PutObject"));
        client().setBucketPolicy(OTHER_ACCOUNT, bucket, policy(List.of(Map.of("Effect", "Allow",
                "Principal", Map.of("AWS", ACCOUNT), "Action", "s3:GetObject", "Resource", resource))));

        Project project = project(ACCOUNT, role, bucket);

        assertRefused(project, "s3:GetObject");
    }
}
