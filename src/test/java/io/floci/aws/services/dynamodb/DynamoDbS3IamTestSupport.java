package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.List;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;

/** The callers, buckets and keys of the tests of what DynamoDB asks of S3 for its caller. */
abstract class DynamoDbS3IamTestSupport {

    static final String ACCOUNT = "741681410061";
    static final String OTHER_ACCOUNT = "741681410062";
    static final Region REGION = Region.US_EAST_1;
    static final String DYNAMODB = statement("Allow", "dynamodb:*", "*");

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    String emptyBucket(String account) {
        String bucket = "dynamodb-s3-" + suffix();
        s3(account, s3 -> s3.createBucket(r -> r.bucket(bucket)));
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), auth(account, "s3"), bucket));
        return bucket;
    }

    List<String> keys(String account, String bucket) {
        return s3(account, s3 -> s3.listObjectsV2(r -> r.bucket(bucket))).contents().stream()
                .map(S3Object::key).toList();
    }

    /** The ARN of a customer managed key of the account. */
    String kmsKey() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, REGION, endpoint)) {
            return kms.createKey(r -> r.description("DynamoDB S3 key")).keyMetadata().arn();
        }
    }

    void bucketPolicy(String account, String bucket, String... statements) {
        s3(account, s3 -> s3.putBucketPolicy(r -> r.bucket(bucket).policy(policy(statements))));
    }

    String grant(AwsCredentials caller, String effect, String action, String bucket) {
        String resource = "s3:ListBucket".equals(action) ? "arn:aws:s3:::" + bucket : object(bucket, "*");
        return "{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":\"" + arn(caller) + "\"},\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\"}";
    }

    /** A statement refusing every write to the bucket that does not give the S3 condition key {@code value}. */
    static String requires(String bucket, String conditionKey, String value) {
        return "{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"s3:PutObject\",\"Resource\":\"" + object(bucket, "*")
                + "\",\"Condition\":{\"StringNotEquals\":{\"" + conditionKey + "\":\"" + value + "\"}}}";
    }

    static String object(String bucket, String key) {
        return "arn:aws:s3:::" + bucket + "/" + key;
    }

    AwsCredentials user(String... statements) {
        String name = "caller-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "p", policy(statements));
        return AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey());
    }

    AwsCredentials session(String role, String policy) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), ACCOUNT, REGION, endpoint)) {
            Credentials session = sts.assumeRole(r -> r.roleArn(role).roleSessionName("caller").policy(policy))
                    .credentials();
            return AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                    session.sessionToken());
        }
    }

    String arn(AwsCredentials caller) {
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), caller, REGION, endpoint)) {
            return sts.getCallerIdentity().arn();
        }
    }

    static AwsCredentials root(String account) {
        return AwsBasicCredentials.create(account, "secret");
    }

    <T> T dynamoDb(AwsCredentials caller, Function<DynamoDbClient, T> body) {
        try (DynamoDbClient db = AwsTestClients.create(DynamoDbClient.builder(), caller, REGION, endpoint)) {
            return body.apply(db);
        }
    }

    <T> T s3(String account, Function<S3Client, T> body) {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, REGION, endpoint)) {
            return body.apply(s3);
        }
    }

    static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }
}
