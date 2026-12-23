package io.floci.aws.services.firehose;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.RedshiftDestination;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** iam:PassRole is asked for the roles a request's own shape defines, so no other member may name one. */
class FirehoseDestinationsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapperBuilder().findAndAddModules().build();

    @Test
    void aRedshiftConfigurationTakesNoRoleFromTheMembersOfAnUpdateOrADescription() {
        JsonNode request = mapper.readTree("""
                {"ClusterJDBCURL": "jdbc:redshift://c1.abc.us-east-1.redshift.amazonaws.com:5439/dev",
                 "RoleARN": "arn:aws:iam::000000000000:role/asked", "CopyCommand": {"DataTableName": "events"},
                 "Username": "loader", "Password": "Password1", "S3Configuration": %1$s,
                 "S3Update": %2$s, "S3DestinationDescription": %2$s, "S3BackupUpdate": %2$s, "S3BackupDescription": %2$s}
                """.formatted(s3("asked"), s3("unasked")));

        RedshiftDestination redshift = FirehoseDestinations.redshiftConfiguration(mapper, request);

        assertEquals("arn:aws:iam::000000000000:role/asked", redshift.getS3().getRoleArn());
        assertNull(redshift.getS3Backup());
    }

    @Test
    void aRedshiftUpdateTakesNoRoleFromTheMembersOfAConfigurationOrADescription() {
        JsonNode request = mapper.readTree("""
                {"S3BackupUpdate": %1$s, "S3Configuration": %2$s, "S3DestinationDescription": %2$s,
                 "S3BackupConfiguration": %2$s, "S3BackupDescription": %2$s}
                """.formatted(s3("asked"), s3("unasked")));

        RedshiftDestination redshift = FirehoseDestinations.redshiftUpdate(mapper, request);

        assertNull(redshift.getS3());
        assertEquals("arn:aws:iam::000000000000:role/asked", redshift.getS3Backup().getRoleArn());
    }

    @Test
    void anExtendedS3ConfigurationTakesNoRoleFromTheMembersOfAnUpdateOrADescription() {
        S3Destination s3 = FirehoseDestinations.extendedS3Configuration(mapper, mapper.readTree("""
                {"S3BackupConfiguration": %1$s, "S3BackupUpdate": %2$s, "S3BackupDescription": %2$s}
                """.formatted(s3("asked"), s3("unasked"))));

        assertEquals("arn:aws:iam::000000000000:role/asked", s3.getS3Backup().getRoleArn());
    }

    @Test
    void anExtendedS3UpdateTakesNoRoleFromTheMembersOfAConfigurationOrADescription() {
        S3Destination s3 = FirehoseDestinations.extendedS3Update(mapper, mapper.readTree("""
                {"S3BackupConfiguration": %1$s, "S3BackupDescription": %1$s}
                """.formatted(s3("unasked"))));

        assertNull(s3.getS3Backup());
    }

    private static String s3(String role) {
        return "{\"BucketARN\": \"arn:aws:s3:::staging\", \"RoleARN\": \"arn:aws:iam::000000000000:role/" + role + "\"}";
    }
}
