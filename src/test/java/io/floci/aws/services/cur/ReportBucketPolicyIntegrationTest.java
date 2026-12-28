package io.floci.aws.services.cur;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CostAndUsageReportFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.costandusagereport.CostAndUsageReportClient;
import software.amazon.awssdk.services.costandusagereport.model.ReportDefinition;
import software.amazon.awssdk.services.costandusagereport.model.ValidationException;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;

import static io.floci.aws.testing.CostAndUsageReportFixtures.dailyReport;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A Cost and Usage Report is created, and delivered, only where its bucket's policy lets
 * {@code billingreports.amazonaws.com} write it for the report's account.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class ReportBucketPolicyIntegrationTest {

    private static final String ACCOUNT = "661100000618";
    private static final String OTHER_ACCOUNT = "661100000619";

    @InjectMock
    FlociDuckClient duck;

    @Inject
    CurService service;

    @Inject
    CurEmissionScheduler scheduler;

    private final String report = "bucket-policy-" + System.nanoTime();
    private final String bucket = report + "-bucket";
    private final String guidePolicy = CostAndUsageReportFixtures.bucketPolicy(bucket, ACCOUNT);

    private CostAndUsageReportClient cur;
    private S3Client s3;

    @BeforeEach
    void createBucket() {
        cur = AwsTestClients.create(CostAndUsageReportClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        s3.createBucket(request -> request.bucket(bucket));
    }

    @AfterEach
    void removeReportAndBucket() {
        try (CostAndUsageReportClient reports = cur; S3Client buckets = s3) {
            reports.deleteReportDefinition(request -> request.reportName(report));
            S3TestClients.deleteBucket(buckets, bucket);
        }
    }

    @Test
    void aReportIsCreatedWhereItsBucketHasThePolicyOfTheGuide() {
        assertEquals(refusalFor(bucket), refusalOf(this::put));

        policy(guidePolicy);
        put();

        assertEquals(List.of(bucket), reportBuckets());
        verifyDelivered(1);
    }

    @Test
    void aReportIsRefusedWhereThePolicyLetsAWSWriteOnlySomethingElse() {
        policy(CostAndUsageReportFixtures.bucketPolicy(bucket, OTHER_ACCOUNT));
        assertEquals(refusalFor(bucket), refusalOf(this::put));

        policy(guidePolicy.replace("billingreports", "cloudtrail"));
        assertEquals(refusalFor(bucket), refusalOf(this::put));

        policy(guidePolicy.replace(bucket + "/*", bucket + "/elsewhere/*"));
        assertEquals(refusalFor(bucket), refusalOf(this::put));

        policy(guidePolicy.replace("\"s3:GetBucketAcl\",", ""));
        assertEquals(refusalFor(bucket), refusalOf(this::put));

        assertEquals(List.of(), reportBuckets());
        verifyDelivered(0);

        policy(guidePolicy.replace(bucket + "/*", bucket + "/reports/" + report + "/*"));
        put();
        verifyDelivered(1);
    }

    @Test
    void aReportIsNotMovedToABucketWhosePolicyDoesNotLetAWSWrite() {
        policy(guidePolicy);
        put();

        ReportDefinition moved = dailyReport(report, bucket + "-none");
        assertEquals(refusalFor(bucket + "-none"), refusalOf(() -> cur.modifyReportDefinition(
                request -> request.reportName(report).reportDefinition(moved))));

        assertEquals(List.of(bucket), reportBuckets());
    }

    @Test
    void aReportIsNoLongerDeliveredOnceThePolicyIsTakenAway() {
        policy(guidePolicy);
        put();
        s3.deleteBucketPolicy(request -> request.bucket(bucket));

        RequestScopes.runAs(ACCOUNT, "us-east-1", () -> {
            assertEquals("SUCCESS", status());
            assertEquals("AccessDenied", assertThrows(AwsException.class,
                    () -> scheduler.emitForReportSync(service.describeReportDefinitions().getFirst(), "us-east-1"))
                    .getErrorCode());
            assertEquals("ERROR", status());
        });
        verifyDelivered(1);
    }

    private String status() {
        return service.describeReportDefinitions().getFirst().getReportStatus();
    }

    private void put() {
        cur.putReportDefinition(request -> request.reportDefinition(dailyReport(report, bucket)));
    }

    private void policy(String document) {
        s3.putBucketPolicy(request -> request.bucket(bucket).policy(document));
    }

    private List<String> reportBuckets() {
        return cur.describeReportDefinitions().reportDefinitions().stream().map(ReportDefinition::s3Bucket).toList();
    }

    private void verifyDelivered(int reports) {
        verify(duck, reports == 0 ? never() : times(reports)).execute(anyString(),
                contains("TO 's3://" + bucket + "/reports/" + report + "/"),
                anyString(), anyString(), anyString(), anyString());
    }

    private static String refusalOf(Runnable call) {
        return assertThrows(ValidationException.class, call::run).awsErrorDetails().errorMessage();
    }

    private static String refusalFor(String bucket) {
        return "Failed to verify customer bucket permission. accountId= " + ACCOUNT + ", bucket name: " + bucket
                + ", bucket region: us-east-1";
    }
}
