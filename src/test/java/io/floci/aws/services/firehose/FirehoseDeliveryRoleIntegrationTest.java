package io.floci.aws.services.firehose;

import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamService;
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

    /** A stream to a new bucket in us-east-1, delivering as a new role that is allowed nothing yet. */
    private void createStream() {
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
        firehose.createDeliveryStream(stream, destination);
    }

    /** Lets the role put the bucket's objects, with {@code more} written after the statement's resource. */
    private void allowPut(String more) {
        iam.putRolePolicy(role, "Put", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:PutObject",
                "Resource":"arn:aws:s3:::%s/*"%s}]}""".formatted(bucket, more));
    }
}
