package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** The callers, buckets and stacks of the tests of who may have Lambda read a package from S3. */
abstract class LambdaS3ReadIamTestSupport {

    static final String ACCOUNT = "741681410041";
    static final String OTHER_ACCOUNT = "741681410042";
    static final Region REGION = Region.US_EAST_1;
    static final String KEY = "packages/code.zip";
    static final String ALLOW_PUBLISH = "{\"Effect\":\"Allow\",\"Action\":[\"lambda:*\",\"cloudformation:*\","
            + "\"iam:PassRole\"],\"Resource\":\"*\"}";
    static final String ALLOW_READ = "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}";
    static final String ALLOW_READ_VERSION =
            "{\"Effect\":\"Allow\",\"Action\":\"s3:GetObjectVersion\",\"Resource\":\"*\"}";
    static final String ALLOW_KMS = "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"*\"}";

    static final byte[] PACKAGE = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 's3';");

    /** All S3 tells a caller outside the bucket owner's organization. */
    static final String OUTSIDE_REFUSAL = "Access Denied";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Creates a stack of {@code template} that fails as {@code action} is refused. */
    void assertStackRefused(AwsCredentials caller, String role, String template, String action) {
        String stack = assertStack(caller, role, template, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString(action + " on resource"));
    }

    String assertStack(AwsCredentials caller, String role, String template, String status) {
        String stack = "s3-package-stack-" + suffix();
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), caller, REGION,
                endpoint)) {
            client.createStack(r -> r.stackName(stack).templateBody(template).roleARN(role));
            CfnStackWaits.awaitStatus(client, stack, status);
        }
        cleanup.register(() -> {
            try (CloudFormationClient root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION,
                    endpoint)) {
                CfnStackWaits.deleteStack(root, stack);
            }
        });
        return stack;
    }

    /** A bucket of {@code account} holding {@link #PACKAGE} under {@link #KEY}. */
    String bucketWithPackage(String account) {
        String bucket = "lambda-package-" + suffix();
        s3(account, s3 -> {
            s3.createBucket(r -> r.bucket(bucket));
            cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), auth(account, "s3"), bucket));
            return s3.putObject(r -> r.bucket(bucket).key(KEY), body());
        });
        return bucket;
    }

    String bucketWithEncryptedPackage() {
        String bucket = bucketWithPackage(ACCOUNT);
        String key;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            key = kms.createKey(r -> r.description("package key")).keyMetadata().arn();
        }
        s3(ACCOUNT, s3 -> s3.putObject(r -> r.bucket(bucket).key(KEY)
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(key), body()));
        return bucket;
    }

    void bucketPolicy(String account, String bucket, String statement) {
        s3(account, s3 -> s3.putBucketPolicy(r -> r.bucket(bucket).policy(policy(statement))));
    }

    <T> T s3(String account, Function<S3Client, T> body) {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, REGION, endpoint)) {
            return body.apply(s3);
        }
    }

    static RequestBody body() {
        return RequestBody.fromBytes(PACKAGE);
    }

    AwsCredentials user(String policy) {
        String name = "package-reader-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy);
        return AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey());
    }

    String arn(AwsCredentials caller) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), caller, REGION, endpoint)) {
            return sts.getCallerIdentity().arn();
        }
    }

    AwsCredentials session(String rolePolicy, String sessionPolicy) {
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "package-session-" + suffix(), rolePolicy);
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), ACCOUNT, REGION, endpoint)) {
            Credentials session = sts.assumeRole(r -> r.roleArn(role).roleSessionName("reader").policy(sessionPolicy))
                    .credentials();
            return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                    session.sessionToken());
        }
    }

    /** A role CloudFormation assumes for a stack of the account. */
    String stackRole(String policy) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "package-stack-" + suffix(),
                policy("{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"cloudformation.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}"), policy);
    }

    static String object(String bucket) {
        return "arn:aws:s3:::" + bucket + "/" + KEY;
    }

    static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    static String deny(String action, String resource) {
        return EnforcementFixtures.statement("Deny", action, resource);
    }

    static String deny(String action, String resource, String condition) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\",\"Condition\":"
                + condition + "}";
    }

    static String statement(String effect, String principal, String action, String resource) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal + ",\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\"}";
    }
}
