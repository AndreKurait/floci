package io.floci.aws.services.bcmdataexports;

import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DataExportFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bcmdataexports.BcmDataExportsClient;
import software.amazon.awssdk.services.bcmdataexports.model.ExecutionStatus;
import software.amazon.awssdk.services.bcmdataexports.model.ExecutionStatusCode;
import software.amazon.awssdk.services.bcmdataexports.model.ExecutionStatusReason;
import software.amazon.awssdk.services.bcmdataexports.model.ExportReference;
import software.amazon.awssdk.services.bcmdataexports.model.ValidationException;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A data export is created, and delivered, only where its bucket's policy lets {@code bcm-data-exports.amazonaws.com}
 * write for the export.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class ExportBucketPolicyIntegrationTest {

    private static final String ACCOUNT = "661100000620";
    private static final String OTHER_ACCOUNT = "661100000621";
    private static final String REFUSED = "S3 bucket permission validation failed";

    @InjectMock
    FlociDuckClient duck;

    private final String name = "bucket-policy-" + System.nanoTime();
    private final String bucket = name + "-bucket";
    private final String guidePolicy = DataExportFixtures.bucketPolicy(bucket, ACCOUNT);

    private BcmDataExportsClient exports;
    private S3Client s3;

    @BeforeEach
    void createBucket() {
        exports = AwsTestClients.create(BcmDataExportsClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        s3.createBucket(request -> request.bucket(bucket));
    }

    @AfterEach
    void removeExportsAndBucket() {
        try (BcmDataExportsClient client = exports; S3Client buckets = s3) {
            exportsOf(client).forEach(export -> client.deleteExport(request -> request.exportArn(export.exportArn())));
            S3TestClients.deleteBucket(buckets, bucket);
        }
    }

    @Test
    void anExportIsCreatedWhereItsBucketHasThePolicyOfTheGuide() {
        assertEquals(REFUSED, refusalOf(this::create));
        assertEquals(List.of(), exportNames());

        policy(guidePolicy);
        String arn = create();

        assertEquals(List.of(name), exportNames());
        assertEquals(ExecutionStatusCode.DELIVERY_SUCCESS, executionOf(arn).statusCode());
        verifyDelivered(1);
    }

    /** The guide's policy names us-east-1, where Data Exports is served, and so does the export's ARN. */
    @Test
    void anExportAClientOfAnotherRegionCreatesIsDeliveredWithThePolicyOfTheGuide() {
        policy(guidePolicy);

        try (BcmDataExportsClient elsewhere =
                AwsTestClients.create(BcmDataExportsClient.builder(), ACCOUNT, Region.EU_WEST_1)) {
            String arn = elsewhere.createExport(request -> request.export(DataExportFixtures.export(name, bucket)))
                    .exportArn();

            assertEquals("arn:aws:bcm-data-exports:us-east-1:" + ACCOUNT + ":export/" + name, arn);
            assertEquals(ExecutionStatusCode.DELIVERY_SUCCESS, executionOf(arn).statusCode());
        }
        verifyDelivered(1);
    }

    @Test
    void anExportIsRefusedWhereThePolicyLetsAWSWriteOnlySomethingElse() {
        for (String other : List.of(DataExportFixtures.bucketPolicy(bucket, OTHER_ACCOUNT),
                guidePolicy.replace("bcm-data-exports.amazonaws.com", "billingreports.amazonaws.com"),
                guidePolicy.replace(":export/*", ":export/another"),
                guidePolicy.replace(bucket + "/*", bucket + "/exports/*"))) {
            policy(other);
            assertEquals(REFUSED, refusalOf(this::create), other);
        }
        assertEquals(List.of(), exportNames());
        verifyDelivered(0);
    }

    @Test
    void anExportIsNotDeliveredWhereThePolicyDoesNotCoverItsObjects() {
        policy(guidePolicy.replace(bucket + "/*", bucket + "/aws-programmatic-access-test-object"));

        ExecutionStatus execution = executionOf(create());

        assertEquals(ExecutionStatusCode.DELIVERY_FAILURE, execution.statusCode());
        assertEquals(ExecutionStatusReason.INSUFFICIENT_PERMISSION, execution.statusReason());
        verifyDelivered(0);
    }

    @Test
    void anExportIsNotMovedToABucketWhosePolicyDoesNotLetAWSWrite() {
        policy(guidePolicy);
        String arn = create();

        assertEquals(REFUSED, refusalOf(() -> exports.updateExport(request -> request.exportArn(arn)
                .export(DataExportFixtures.export(name, bucket + "-none")))));

        assertEquals(bucket, exports.getExport(request -> request.exportArn(arn)).export()
                .destinationConfigurations().s3Destination().s3Bucket());
        verifyDelivered(1);
    }

    private String create() {
        return exports.createExport(request -> request.export(DataExportFixtures.export(name, bucket))).exportArn();
    }

    private void policy(String document) {
        s3.putBucketPolicy(request -> request.bucket(bucket).policy(document));
    }

    private List<String> exportNames() {
        return exportsOf(exports).stream().map(ExportReference::exportName).toList();
    }

    private static List<ExportReference> exportsOf(BcmDataExportsClient client) {
        return client.listExports(request -> { }).exports();
    }

    private ExecutionStatus executionOf(String arn) {
        return exports.listExecutions(request -> request.exportArn(arn)).executions().getFirst().executionStatus();
    }

    private void verifyDelivered(int deliveries) {
        verify(duck, times(deliveries)).execute(anyString(), contains("TO 's3://" + bucket + "/exports/" + name + "/"),
                anyString(), anyString(), anyString(), anyString());
    }

    private static String refusalOf(Runnable call) {
        return assertThrows(ValidationException.class, call::run).awsErrorDetails().errorMessage();
    }
}
