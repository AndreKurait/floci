package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.TestAccount;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleWithSamlResponse;
import software.amazon.awssdk.services.sts.model.AssumeRoleWithWebIdentityResponse;
import software.amazon.awssdk.services.sts.model.AssumedRoleUser;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

final class FederatedSessionAssertions {

    private FederatedSessionAssertions() {
    }

    static void assertIdentity(URI endpoint, IamService iam, Role role, String sessionName,
                               AssumeRoleWithWebIdentityResponse response) {
        assertIdentity(endpoint, iam, role, sessionName, response.credentials(), response.assumedRoleUser());
    }

    static void assertIdentity(URI endpoint, IamService iam, Role role, String sessionName,
                               AssumeRoleWithSamlResponse response) {
        assertIdentity(endpoint, iam, role, sessionName, response.credentials(), response.assumedRoleUser());
    }

    private static void assertIdentity(URI endpoint, IamService iam, Role role, String sessionName,
                                       Credentials credentials, AssumedRoleUser assumedRoleUser) {
        GetCallerIdentityResponse identity;
        try (StsClient caller = AwsTestClients.create(StsClient.builder(), AwsSessionCredentials.create(
                credentials.accessKeyId(), credentials.secretAccessKey(), credentials.sessionToken()),
                Region.US_EAST_1, endpoint)) {
            identity = caller.getCallerIdentity();
        }
        assertAll(
                () -> assertEquals(role.roleId() + ":" + sessionName, assumedRoleUser.assumedRoleId()),
                () -> assertEquals(assumedRoleUser.arn(), identity.arn()),
                () -> assertEquals(role.roleId() + ":" + sessionName, identity.userId()),
                () -> assertEquals(Map.of("team", "federated"),
                        iam.resolveCallerArns(credentials.accessKeyId()).orElseThrow().principalTags()));
    }

    /**
     * The session's requests carry {@code key} with {@code value} and no other: in its role's own policy, in a
     * bucket's and in the trust policy of a role it assumes.
     */
    static void assertCarried(TestAccount account, Role role, Credentials session, String key, String value) {
        String bucket = "session-keys-" + account.id();
        Role child = account.role(IamTestPolicies.trust(role.arn(), "\"sts:AssumeRole\""),
                IamTestPolicies.allow("\"s3:*\"", "*"));
        S3Client owner = account.client(S3Client.builder().forcePathStyle(true));
        owner.createBucket(request -> request.bucket(bucket));
        try {
            S3Client reader = account.client(S3Client.builder().forcePathStyle(true), session);
            StsClient caller = account.client(StsClient.builder(), session);
            for (String named : List.of(value, "other")) {
                boolean holds = named.equals(value);
                account.setPolicy(role, IamTestPolicies.allowIf(IamTestPolicies.equal(key, named),
                        "\"iam:ListRoles\""));
                assertAllowed(holds, account.client(IamClient.builder(), session)::listRoles);

                account.setPolicy(role, IamTestPolicies.allow("\"*\"", "*"));
                String policy = IamTestPolicies.deny(IamTestPolicies.trustIf(IamTestPolicies.equal(key, named),
                        role.arn(), "\"s3:ListBucket\",\"Resource\":\"arn:aws:s3:::" + bucket + "\""));
                owner.putBucketPolicy(request -> request.bucket(bucket).policy(policy));
                assertAllowed(!holds, () -> reader.listObjectsV2(request -> request.bucket(bucket)));

                account.setTrust(child, IamTestPolicies.trustIf(IamTestPolicies.equal(key, named), role.arn(),
                        "\"sts:AssumeRole\""));
                assertAllowed(holds, () -> caller.assumeRole(request -> request.roleArn(child.arn())
                        .roleSessionName("chain")));
            }
        } finally {
            owner.deleteBucket(request -> request.bucket(bucket));
        }
    }

    static void assertAllowed(boolean allowed, Executable call) {
        if (allowed) {
            assertDoesNotThrow(call);
        } else {
            AwsSdkErrors.assertAwsError("AccessDenied", 403, call);
        }
    }
}
