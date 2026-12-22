package io.floci.aws.services.cur;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.UsageLine;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement a Cost and Usage Report reaches its bucket only where the bucket's policy grants the billing
 * service the write, as the CUR user guide's bucket policy does: {@code billingreports.amazonaws.com} allowed
 * {@code s3:PutObject}, conditioned on {@code aws:SourceArn} naming the report definition and {@code aws:SourceAccount}.
 */
@QuarkusTest
@TestProfile(SidecarIamEnforcementProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class CurDeliveryIamEnforcementDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Instant JAN_15 = Instant.parse("2026-01-15T00:00:00Z");
    private static final Instant JAN_16 = Instant.parse("2026-01-16T00:00:00Z");

    @Inject
    ParquetEmitter emitter;

    @Inject
    S3Service s3Service;

    private String bucket;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @AfterEach
    void cleanUp() {
        if (bucket != null) {
            RequestScopes.runAs(ACCOUNT, () -> {
                for (S3Object object : s3Service.listObjects(bucket, "", null, 1000)) {
                    s3Service.deleteObject(bucket, object.getKey());
                }
                try {
                    s3Service.deleteBucketPolicy(bucket);
                } catch (AwsException noPolicy) {
                    // the denied case sets none
                }
                s3Service.deleteBucket(bucket);
            });
        }
    }

    @Test
    @Timeout(120)
    void aBucketGrantingTheBillingServiceNothingGetsNoReport() {
        bucket = "cur-delivery-denied-" + System.nanoTime();
        RequestScopes.runAs(ACCOUNT, () -> s3Service.createBucket(bucket, "us-east-1"));

        AwsException refused = assertThrows(AwsException.class, () -> RequestScopes.callAs(ACCOUNT,
                () -> emitter.emit("denied", bucket, "billing", lines(), ACCOUNT,
                        ParquetEmitter.Delivery.report("us-east-1", ACCOUNT, "denied"))));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(RequestScopes.callAs(ACCOUNT, () -> s3Service.listObjects(bucket, "", null, 10)).isEmpty());
    }

    @Test
    @Timeout(120)
    void aBucketPolicyGrantingTheBillingServiceForTheReportReceivesIt() {
        bucket = "cur-delivery-granted-" + System.nanoTime();
        RequestScopes.runAs(ACCOUNT, () -> {
            s3Service.createBucket(bucket, "us-east-1");
            s3Service.putBucketPolicy(bucket, """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                    "Principal":{"Service":"billingreports.amazonaws.com"},"Action":"s3:PutObject",
                    "Resource":"arn:aws:s3:::%s/*","Condition":{
                    "StringEquals":{"aws:SourceArn":"arn:aws:cur:us-east-1:%s:definition/granted",
                    "aws:SourceAccount":"%s"}}}]}""".formatted(bucket, ACCOUNT, ACCOUNT));
        });

        ParquetEmitter.Result result = RequestScopes.callAs(ACCOUNT,
                () -> emitter.emit("granted", bucket, "billing", lines(), ACCOUNT,
                        ParquetEmitter.Delivery.report("us-east-1", ACCOUNT, "granted")));

        assertEquals(2, result.rowCount());
        assertTrue(RequestScopes.callAs(ACCOUNT, () -> s3Service.getObject(bucket, result.key())).getSize() > 0);
    }

    private static List<UsageLine> lines() {
        return List.of(
                new UsageLine(JAN_15, JAN_16, "AmazonEC2", "us-east-1", "BoxUsage:t3.micro", "RunInstances",
                        UsageLine.RECORD_TYPE_USAGE, ACCOUNT, "i-delivery-1", Map.of(), 24.0, "Hrs"),
                new UsageLine(JAN_15, JAN_16, "AmazonEC2", "us-east-1", "BoxUsage:t3.micro", "RunInstances",
                        UsageLine.RECORD_TYPE_USAGE, ACCOUNT, "i-delivery-2", Map.of(), 12.0, "Hrs"));
    }
}
