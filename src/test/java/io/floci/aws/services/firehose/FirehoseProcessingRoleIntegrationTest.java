package io.floci.aws.services.firehose;

import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.FirehoseRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement a delivery stream runs its transform function as the processor's role and reads the Glue table
 * of its format conversion as the schema's role. A role that may not leaves the function unrun and the table unread, and
 * every record goes to the error output with the error of the Firehose developer guide.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class FirehoseProcessingRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER = "444455556666";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:transform";
    private static final String OTHER_FUNCTION = "arn:aws:lambda:us-east-1:" + OTHER + ":function:transform";

    @Inject
    FirehoseService firehose;

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @Inject
    ObjectMapper mapper;

    @InjectMock
    LambdaService lambda;

    private final long suffix = System.nanoTime();
    private final String bucket = "firehose-processing-" + suffix;
    private final String delivery = "firehose-delivery-" + suffix;
    private final String processing = "firehose-processing-" + suffix;
    private final String stream = "processing-role-" + suffix;
    private List<byte[]> invocations;

    @BeforeEach
    void setUp() {
        s3.createBucket(bucket, "us-east-1");
        for (String role : List.of(delivery, processing)) {
            iam.createRole(role, "/", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                    "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole",
                    "Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}]}""".formatted(ACCOUNT), null, 0, null);
        }
        allow(delivery, "s3:PutObject", "arn:aws:s3:::" + bucket + "/*");
        // Allows nothing the tests need, so a role that is refused has a policy to delete as well.
        allow(processing, "s3:PutObject", "arn:aws:s3:::" + bucket + "/*");
        invocations = FirehoseRequests.answerTransforms(lambda, (recordId, index) -> "{\"recordId\":\"" + recordId
                + "\",\"result\":\"Ok\",\"data\":\"" + FirehoseRequests.encode("changed") + "\"}");
    }

    @AfterEach
    void cleanUp() {
        firehose.deleteDeliveryStream(stream);
        for (S3Object object : s3.listObjects(bucket, "", null, 1000)) {
            s3.deleteObject(bucket, object.getKey());
        }
        s3.deleteBucket(bucket);
        for (String role : List.of(delivery, processing)) {
            iam.deleteRolePolicy(role, "Calls");
            iam.deleteRole(role);
        }
    }

    @Test
    void aRoleThatMayNotInvokeTheFunctionSendsTheRecordsToTheErrorOutputAndTheFunctionDoesNotRun() {
        createTransformingStream(FUNCTION);

        put("one");

        assertEquals(0, invocations.size());
        assertTrue(objects("data/").isEmpty());
        String error = onlyObject("errors/processing-failed/");
        assertTrue(error.contains("\"errorCode\":\"Lambda.InvokeAccessDenied\""), error);
        assertTrue(error.contains("\"rawData\":\"" + FirehoseRequests.encode("one") + "\""), error);

        allow(processing, "lambda:InvokeFunction", FUNCTION);
        put("two");

        assertEquals(1, invocations.size());
        assertEquals("changed", onlyObject("data/").strip());
    }

    @Test
    void anotherAccountsFunctionRunsOnlyWhenItsOwnPolicyAllowsTheRoleToo() {
        createTransformingStream(OTHER_FUNCTION);
        allow(processing, "lambda:InvokeFunction", OTHER_FUNCTION);

        put("one");

        assertEquals(0, invocations.size());
        assertTrue(onlyObject("errors/processing-failed/").contains("Lambda.InvokeAccessDenied"));

        when(lambda.policyStatements(OTHER, "us-east-1", "transform")).thenReturn(List.of(Map.of("Sid", "firehose",
                "Effect", "Allow", "Principal", Map.of("AWS", roleArn(processing)),
                "Action", "lambda:InvokeFunction", "Resource", OTHER_FUNCTION)));
        put("two");

        assertEquals(1, invocations.size());
        assertEquals("changed", onlyObject("data/").strip());
    }

    /** The table does not exist, which only a role that may read it is told. */
    @Test
    void theGlueTableOfAConversionIsReadOnlyByARoleThatMay() {
        create("""
                "BufferingHints":{"SizeInMBs":64,"IntervalInSeconds":900},
                "DataFormatConversionConfiguration":{"Enabled":true,
                "SchemaConfiguration":{"RoleARN":"%s","DatabaseName":"sales","TableName":"orders"},
                "InputFormatConfiguration":{"Deserializer":{"OpenXJsonSerDe":{}}},
                "OutputFormatConfiguration":{"Serializer":{"ParquetSerDe":{}}}}""".formatted(roleArn(processing)));

        put("{\"id\":1}");

        String refused = onlyObject("errors/format-conversion-failed/");
        assertTrue(refused.contains("\"lastErrorCode\":\"DataFormatConversion.AccessDenied\""), refused);

        allow(processing, "glue:GetTable", "arn:aws:glue:us-east-1:" + ACCOUNT + ":*");
        put("{\"id\":2}");

        assertTrue(objects("errors/format-conversion-failed/").stream()
                .anyMatch(object -> object.contains("DataFormatConversion.EntityNotFoundException")));
    }

    private void createTransformingStream(String functionArn) {
        create("""
                "BufferingHints":{"SizeInMBs":5,"IntervalInSeconds":900},
                "ProcessingConfiguration":{"Enabled":true,"Processors":[{"Type":"Lambda","Parameters":[
                {"ParameterName":"LambdaArn","ParameterValue":"%s"},
                {"ParameterName":"RoleArn","ParameterValue":"%s"}]}]}""".formatted(functionArn, roleArn(processing)));
    }

    private void create(String settings) {
        firehose.createDeliveryStream(stream, mapper.readValue("""
                {"RoleARN":"%s","BucketARN":"arn:aws:s3:::%s","CompressionFormat":"UNCOMPRESSED","Prefix":"data/",
                "ErrorOutputPrefix":"errors/!{firehose:error-output-type}/",%s}"""
                .formatted(roleArn(delivery), bucket, settings), S3Destination.class));
    }

    private void put(String record) {
        firehose.putRecord(stream, new Record(record.getBytes(StandardCharsets.UTF_8)));
        firehose.flush(stream);
    }

    private void allow(String role, String action, String resource) {
        iam.putRolePolicy(role, "Calls", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource));
    }

    private String onlyObject(String prefix) {
        List<String> found = objects(prefix);
        assertEquals(1, found.size(), prefix);
        return found.getFirst();
    }

    private List<String> objects(String prefix) {
        return s3.listObjects(bucket, prefix, null, 100).stream()
                .map(object -> new String(s3.getObject(bucket, object.getKey()).getData(), StandardCharsets.UTF_8))
                .toList();
    }

    private static String roleArn(String role) {
        return "arn:aws:iam::" + ACCOUNT + ":role/" + role;
    }
}
