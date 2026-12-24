package io.floci.aws.services.firehose;

import io.floci.aws.services.firehose.model.DeliveryStreamDescription.EncryptionConfiguration;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.KmsEncryptionConfig;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement a delivery stream writes to its bucket as its destination's role, as on AWS: the role has to
 * trust {@code firehose.amazonaws.com}, here with the {@code sts:ExternalId} condition of the Firehose developer
 * guide's trust policy, and be allowed {@code s3:PutObject}. Until it is, nothing is delivered and the records stay
 * buffered; once it is, the next flush delivers them.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class FirehoseDeliveryRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Inject
    FirehoseService firehose;

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @Inject
    KmsService kms;

    private String bucket;
    private String role;
    private String stream;

    @AfterEach
    void cleanUp() {
        if (stream != null) {
            firehose.deleteDeliveryStream(stream);
        }
        if (bucket != null) {
            for (S3Object object : s3.listObjects(bucket, "", null, 1000)) {
                s3.deleteObject(bucket, object.getKey());
            }
            s3.deleteBucket(bucket);
        }
        if (role != null) {
            try {
                iam.deleteRolePolicy(role, "Put");
            } catch (RuntimeException none) {
                // the refused case attaches none
            }
            iam.deleteRole(role);
        }
    }

    @Test
    void aRoleThatMayNotPutTheObjectGetsNothingDeliveredUntilItMay() {
        createStream();

        firehose.putRecord(stream, new Record("{\"n\":1}".getBytes(StandardCharsets.UTF_8)));
        firehose.flush(stream);
        assertTrue(s3.listObjects(bucket, "", null, 10).isEmpty());

        allowPut("");
        firehose.flush(stream);

        List<S3Object> delivered = s3.listObjects(bucket, "", null, 10);
        assertEquals(1, delivered.size());
    }

    /**
     * A bucket's ARN names no Region, so a statement on {@code aws:RequestedRegion} is decided by the Region S3 is
     * called in.
     */
    @Test
    void aRoleMayPutTheObjectOnlyInTheRegionItsPolicyNames() {
        createStream();
        firehose.putRecord(stream, new Record("{\"n\":1}".getBytes(StandardCharsets.UTF_8)));

        allowPut("""
                ,"Condition":{"StringNotEquals":{"aws:RequestedRegion":"us-east-1"}}""");
        firehose.flush(stream);
        assertTrue(s3.listObjects(bucket, "", null, 10).isEmpty());

        allowPut("""
                },{"Effect":"Deny","Action":"s3:PutObject","Resource":"*",
                "Condition":{"StringEquals":{"aws:RequestedRegion":"us-east-1"}}""");
        firehose.flush(stream);
        assertTrue(s3.listObjects(bucket, "", null, 10).isEmpty());

        allowPut("""
                ,"Condition":{"StringEquals":{"aws:RequestedRegion":"us-east-1"}}""");
        firehose.flush(stream);
        assertEquals(1, s3.listObjects(bucket, "", null, 10).size());
    }

    /** S3 asks AWS KMS for the bucket's key as who writes the object, which is the role of the location. */
    @Test
    void aBucketWithAKeyIsWrittenToOnlyByARoleThatMayUseTheKey() {
        S3Destination destination = createBucketAndRole();
        destination.setPrefix("data/");
        S3Destination backup = new S3Destination();
        backup.setBucketArn(destination.getBucketArn());
        backup.setRoleArn(destination.getRoleArn());
        backup.setPrefix("backup/");
        destination.setS3BackupMode("Enabled");
        destination.setS3Backup(backup);
        firehose.createDeliveryStream(stream, destination);
        String key = kms.createKey(bucket, "us-east-1").getArn();
        s3.putBucketEncryption(bucket, """
                <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>
                <SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>%s</KMSMasterKeyID>
                </ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>""".formatted(key));
        firehose.putRecord(stream, new Record("{\"n\":1}".getBytes(StandardCharsets.UTF_8)));

        allowPut("");
        firehose.flush(stream);
        assertTrue(s3.listObjects(bucket, "", null, 10).isEmpty());

        allowPut("""
                },{"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s\"""".formatted(key));
        firehose.flush(stream);
        assertEquals(List.of("backup/", "data/"), s3.listObjects(bucket, "", null, 10).stream()
                .map(object -> object.getKey().substring(0, object.getKey().indexOf('/') + 1)).toList());
    }

    /** The guide has the role need {@code kms:GenerateDataKey} on the key a location names, as on a bucket's. */
    @Test
    void aLocationWithAKeyIsWrittenToUnderThatKeyOnlyByARoleThatMayUseIt() {
        S3Destination destination = createBucketAndRole();
        String key = kms.createKey(bucket, "us-east-1").getArn();
        destination.setPrefix("data/");
        destination.setEncryptionConfiguration(encryptedWith(key));
        S3Destination backup = new S3Destination();
        backup.setBucketArn(destination.getBucketArn());
        backup.setRoleArn(destination.getRoleArn());
        backup.setPrefix("backup/");
        backup.setEncryptionConfiguration(encryptedWith(key));
        destination.setS3BackupMode("Enabled");
        destination.setS3Backup(backup);
        firehose.createDeliveryStream(stream, destination);
        // The bucket takes what is encrypted with the key alone, which the write says of itself.
        s3.putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:PutObject",
                 "Resource":"arn:aws:s3:::%s/*","Condition":{"StringNotEquals":{
                   "s3:x-amz-server-side-encryption-aws-kms-key-id":"%s"}}}]}""".formatted(bucket, key));
        firehose.putRecord(stream, new Record("{\"n\":1}".getBytes(StandardCharsets.UTF_8)));

        allowPut("");
        firehose.flush(stream);
        assertTrue(s3.listObjects(bucket, "", null, 10).isEmpty());

        allowPut("""
                },{"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s\"""".formatted(key));
        firehose.flush(stream);
        List<S3Object> written = s3.listObjects(bucket, "", null, 10);
        assertEquals(List.of("backup/", "data/"), written.stream()
                .map(object -> object.getKey().substring(0, object.getKey().indexOf('/') + 1)).toList());
        for (S3Object object : written) {
            assertEquals(key, s3.headObject(bucket, object.getKey()).getSseKmsKeyId());
        }
    }

    private static EncryptionConfiguration encryptedWith(String keyArn) {
        KmsEncryptionConfig key = new KmsEncryptionConfig();
        key.setAwsKmsKeyArn(keyArn);
        EncryptionConfiguration encryption = new EncryptionConfiguration();
        encryption.setKmsEncryptionConfig(key);
        return encryption;
    }

    /** A stream to a new bucket in us-east-1, delivering as a new role that is allowed nothing yet. */
    private void createStream() {
        S3Destination destination = createBucketAndRole();
        firehose.createDeliveryStream(stream, destination);
    }

    /** The destination of a new stream: a new bucket in us-east-1, and a new role that is allowed nothing yet. */
    private S3Destination createBucketAndRole() {
        long suffix = System.nanoTime();
        bucket = "firehose-role-" + suffix;
        role = "firehose-delivery-" + suffix;
        stream = "role-checked-" + suffix;
        s3.createBucket(bucket, "us-east-1");
        iam.createRole(role, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}]}""".formatted(ACCOUNT), null, 0, null);
        S3Destination destination = new S3Destination();
        destination.setBucketArn("arn:aws:s3:::" + bucket);
        destination.setRoleArn("arn:aws:iam::" + ACCOUNT + ":role/" + role);
        destination.setCompressionFormat("UNCOMPRESSED");
        return destination;
    }

    /** Lets the role put the bucket's objects, with {@code more} written after the statement's resource. */
    private void allowPut(String more) {
        iam.putRolePolicy(role, "Put", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:PutObject",
                "Resource":"arn:aws:s3:::%s/*"%s}]}""".formatted(bucket, more));
    }
}
