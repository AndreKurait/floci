package io.floci.aws.testing;

import software.amazon.awssdk.services.bcmdataexports.model.CompressionOption;
import software.amazon.awssdk.services.bcmdataexports.model.Export;
import software.amazon.awssdk.services.bcmdataexports.model.FormatOption;
import software.amazon.awssdk.services.bcmdataexports.model.FrequencyOption;
import software.amazon.awssdk.services.bcmdataexports.model.OverwriteOption;
import software.amazon.awssdk.services.bcmdataexports.model.S3OutputType;

/** A data export and the policy its bucket needs. */
public final class DataExportFixtures {

    private DataExportFixtures() {
    }

    /** An export of the Cost and Usage Report table written under {@code exports} in {@code bucket}, in us-east-1. */
    public static Export export(String name, String bucket) {
        return Export.builder().name(name)
                .dataQuery(query -> query.queryStatement("SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT"))
                .refreshCadence(cadence -> cadence.frequency(FrequencyOption.SYNCHRONOUS))
                .destinationConfigurations(destination -> destination.s3Destination(s3 -> s3
                        .s3Bucket(bucket).s3Prefix("exports").s3Region("us-east-1")
                        .s3OutputConfigurations(output -> output.format(FormatOption.PARQUET)
                                .compression(CompressionOption.PARQUET).outputType(S3OutputType.CUSTOM)
                                .overwrite(OverwriteOption.OVERWRITE_REPORT))))
                .build();
    }

    /**
     * The policy the AWS Data Exports user guide gives for {@code bucket}, a bucket for exports of {@code account}
     * ("Setting up an Amazon S3 bucket for data exports").
     */
    public static String bucketPolicy(String bucket, String account) {
        return """
                {"Version":"2012-10-17","Statement":[{"Sid":"EnableAWSDataExportsToWriteToS3","Effect":"Allow",
                  "Principal":{"Service":["bcm-data-exports.amazonaws.com"]},"Action":["s3:PutObject"],
                  "Resource":"arn:aws:s3:::%1$s/*","Condition":{
                    "ArnLike":{"aws:SourceArn":"arn:aws:bcm-data-exports:us-east-1:%2$s:export/*"},
                    "StringEquals":{"aws:SourceAccount":"%2$s"}}}]}""".formatted(bucket, account);
    }
}
