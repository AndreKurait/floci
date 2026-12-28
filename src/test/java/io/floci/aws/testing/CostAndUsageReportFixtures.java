package io.floci.aws.testing;

import software.amazon.awssdk.services.costandusagereport.model.CompressionFormat;
import software.amazon.awssdk.services.costandusagereport.model.ReportDefinition;
import software.amazon.awssdk.services.costandusagereport.model.ReportFormat;
import software.amazon.awssdk.services.costandusagereport.model.SchemaElement;
import software.amazon.awssdk.services.costandusagereport.model.TimeUnit;

/** A Cost and Usage Report and the policy its bucket needs. */
public final class CostAndUsageReportFixtures {

    private CostAndUsageReportFixtures() {
    }

    /** A daily Parquet report written under {@code reports} in {@code bucket}, in us-east-1. */
    public static ReportDefinition dailyReport(String name, String bucket) {
        return ReportDefinition.builder().reportName(name).timeUnit(TimeUnit.DAILY).format(ReportFormat.PARQUET)
                .compression(CompressionFormat.PARQUET).additionalSchemaElements(SchemaElement.RESOURCES)
                .s3Bucket(bucket).s3Prefix("reports").s3Region("us-east-1").build();
    }

    /**
     * The policy the Cost and Usage Reports user guide gives for {@code bucket}, a report bucket of {@code account}
     * ("Setting up an Amazon S3 bucket for Cost and Usage Reports").
     */
    public static String bucketPolicy(String bucket, String account) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"Service":"billingreports.amazonaws.com"},
                   "Action":["s3:GetBucketAcl","s3:GetBucketPolicy"],"Resource":"arn:aws:s3:::%1$s",
                   "Condition":{"StringEquals":{"aws:SourceArn":"arn:aws:cur:us-east-1:%2$s:definition/*",
                                                "aws:SourceAccount":"%2$s"}}},
                  {"Sid":"Stmt1335892526596","Effect":"Allow","Principal":{"Service":"billingreports.amazonaws.com"},
                   "Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*",
                   "Condition":{"StringEquals":{"aws:SourceArn":"arn:aws:cur:us-east-1:%2$s:definition/*",
                                                "aws:SourceAccount":"%2$s"}}}]}""".formatted(bucket, account);
    }
}
