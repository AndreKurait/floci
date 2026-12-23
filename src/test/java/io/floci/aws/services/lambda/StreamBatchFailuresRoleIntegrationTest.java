package io.floci.aws.services.lambda;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforced, Lambda writes the record of a discarded stream batch to an S3 destination with the function's
 * execution role: it needs {@code s3:PutObject} on the object and, for a bucket that encrypts with a customer's KMS
 * key, {@code kms:GenerateDataKey} on the key. The poller's thread, as this test's, has no caller of its own.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StreamBatchFailuresRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final StreamBatchFailures.DiscardedBatch BATCH = new StreamBatchFailures.DiscardedBatch(
            "DDBStreamBatchInfo", "shardId-000000000000", "s1", "s1",
            "2026-10-20T12:07:26Z", "2026-10-20T12:07:26Z", 1,
            "arn:aws:dynamodb:us-east-1:000000000000:table/t/stream/2026-08-01T00:00:00.000", () -> "{\"Records\":[]}");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    StreamBatchFailures failures;

    @Inject
    IamService iam;

    @Inject
    LambdaFunctionStore functions;

    private final String name = "on-failure-" + UUID.randomUUID();
    private S3Client s3;
    private KmsClient kms;
    private String keyArn;
    private LambdaFunction function;

    @BeforeEach
    void createFunctionAndEncryptedBucket() {
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1, endpoint);
        kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint);
        keyArn = kms.createKey().keyMetadata().arn();
        s3.createBucket(request -> request.bucket(name));
        s3.putBucketEncryption(request -> request.bucket(name).serverSideEncryptionConfiguration(config -> config
                .rules(rule -> rule.applyServerSideEncryptionByDefault(byDefault -> byDefault
                        .sseAlgorithm(ServerSideEncryption.AWS_KMS).kmsMasterKeyID(keyArn)))));
        function = new LambdaFunction();
        function.setFunctionName(name);
        function.setVersion("$LATEST");
        function.setRole(iam.createRole(name, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"Service":"lambda.amazonaws.com"}}]}""", null, 3600, null).getArn());
        functions.saveForAccount(ACCOUNT, "us-east-1", function);
    }

    @AfterEach
    void remove() {
        try {
            objects().forEach(object -> s3.deleteObject(request -> request.bucket(name).key(object.key())));
            s3.deleteBucket(request -> request.bucket(name));
            functions.delete("us-east-1", name);
            iam.deleteRolePolicy(name, "Write");
            iam.deleteRole(name);
            kms.scheduleKeyDeletion(request -> request.keyId(keyArn).pendingWindowInDays(7));
        } finally {
            s3.close();
            kms.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"s3:PutObject, kms:GenerateDataKey, 1", "s3:PutObject, kms:Decrypt, 0",
            "s3:GetObject, kms:GenerateDataKey, 0"})
    void theExecutionRoleNeedsTheObjectAndItsKey(String onObjects, String onKey, int written) {
        iam.putRolePolicy(name, "Write", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"%s","Resource":"arn:aws:s3:::%s/aws/*"},
                {"Effect":"Allow","Action":"s3:ListBucket","Resource":"arn:aws:s3:::%s"},
                {"Effect":"Allow","Action":"%s","Resource":"%s"}]}""".formatted(onObjects, name, name, onKey, keyArn));

        failures.sendToOnFailureDestination(mapping(), function.getRole(), BATCH, new InvokeResult(),
                11, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        List<S3Object> objects = objects();
        assertEquals(written, objects.size());
        for (S3Object object : objects) {
            assertTrue(s3.getObjectAsBytes(request -> request.bucket(name).key(object.key())).asUtf8String()
                    .contains("\"condition\":\"RetryAttemptsExhausted\""));
        }
    }

    @Test
    void anExecutionRoleLambdaMayNotAssumeWritesNothing() {
        iam.putRolePolicy(name, "Write", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:*","kms:*"],"Resource":"*"}]}""");
        iam.updateAssumeRolePolicy(name, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"Service":"ec2.amazonaws.com"}}]}""");

        assertFalse(failures.sendToOnFailureDestination(mapping(), function.getRole(), BATCH, new InvokeResult(), 11,
                StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED));

        assertEquals(List.of(), objects());
    }

    private List<S3Object> objects() {
        return s3.listObjectsV2(request -> request.bucket(name)).contents();
    }

    private EventSourceMapping mapping() {
        EventSourceMapping mapping = new EventSourceMapping();
        mapping.setUuid("esm-1");
        mapping.setAccountId(ACCOUNT);
        mapping.setRegion("us-east-1");
        mapping.setFunctionName(name);
        mapping.setEventSourceArn(BATCH.streamArn());
        EventSourceMapping.OnFailure onFailure = new EventSourceMapping.OnFailure();
        onFailure.setDestination("arn:aws:s3:::" + name);
        EventSourceMapping.DestinationConfig destinations = new EventSourceMapping.DestinationConfig();
        destinations.setOnFailure(onFailure);
        mapping.setDestinationConfig(destinations);
        return mapping;
    }
}
