package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.InvalidArgumentException;
import software.amazon.awssdk.services.kinesis.model.KinesisException;
import software.amazon.awssdk.services.kinesis.model.ResourceNotFoundException;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.kinesis.KinesisResourcePolicyServiceTest.ACCOUNT;
import static io.floci.aws.services.kinesis.KinesisResourcePolicyServiceTest.DENY;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PutResourcePolicy, GetResourcePolicy and DeleteResourcePolicy as Terraform's {@code aws_kinesis_resource_policy}
 * drives them: put on create and update, get on read, delete on destroy, for a stream or a consumer ARN.
 */
@QuarkusTest
class KinesisResourcePolicyIntegrationTest {

    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
            "Principal":{"AWS":"arn:aws:iam::111122223333:root"},\
            "Action":"kinesis:GetRecords","Resource":"*"}]}""";
    /** The service tests' document, whose surrounding whitespace a round trip must keep. */
    private static final String SERVICE_POLICY = KinesisResourcePolicyServiceTest.POLICY;

    private KinesisClient kinesis;
    private String stream;
    private String streamArn;

    @BeforeEach
    void createStream() {
        kinesis = AwsTestClients.create(KinesisClient.builder(), "test", Region.EU_CENTRAL_2);
        stream = "policy-" + UUID.randomUUID();
        kinesis.createStream(request -> request.streamName(stream).shardCount(1));
        streamArn = kinesis.describeStreamSummary(request -> request.streamName(stream))
                .streamDescriptionSummary().streamARN();
    }

    @AfterEach
    void deleteStream() {
        kinesis.deleteStream(request -> request.streamName(stream).enforceConsumerDeletion(true));
        kinesis.close();
    }

    @Test
    void getReturnsThePolicyPutOnAStream() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void putReplacesTheStreamsPolicy() {
        String updated = POLICY.replace("kinesis:GetRecords", "kinesis:DescribeStream");
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(updated));

        assertEquals(updated, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void aMalformedPolicyIsRejectedAndKeepsTheStoredOne() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        assertThrows(InvalidArgumentException.class,
                () -> kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy("not-json")));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void aPutWithoutPolicyIsRejectedAndKeepsTheStoredOne() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        assertThrows(InvalidArgumentException.class,
                () -> kinesis.putResourcePolicy(request -> request.resourceARN(streamArn)));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void getReturnsAnEmptyDocumentForAStreamWithoutAPolicy() {
        assertEquals("{}", kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void deleteRemovesTheStreamsPolicy() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        kinesis.deleteResourcePolicy(request -> request.resourceARN(streamArn));

        assertEquals("{}", kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void deleteWithoutAPolicyIsResourceNotFound() {
        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.deleteResourcePolicy(request -> request.resourceARN(streamArn)));
    }

    @Test
    void consumerKeepsItsOwnPolicy() {
        String consumerArn = kinesis.registerStreamConsumer(request -> request.streamARN(streamArn)
                .consumerName("policy-consumer")).consumer().consumerARN();

        kinesis.putResourcePolicy(request -> request.resourceARN(consumerArn).policy(POLICY));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(consumerArn)).policy());
        assertEquals("{}", kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void policyCallsOnAMissingStreamAreResourceNotFound() {
        String missingArn = streamArn.replace(stream, "missing-" + UUID.randomUUID());

        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.putResourcePolicy(request -> request.resourceARN(missingArn).policy(POLICY)));
        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.getResourcePolicy(request -> request.resourceARN(missingArn)));
        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.deleteResourcePolicy(request -> request.resourceARN(missingArn)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "cn-north-1", "us-gov-west-1"})
    void nativeSdkStoresReadsAndDeletesBothResourceKindsInEachPartition(String region) {
        String name = "policy-" + UUID.randomUUID();
        try (KinesisClient client = AwsTestClients.create(KinesisClient.builder(), ACCOUNT, Region.of(region))) {
            client.createStream(r -> r.streamName(name).shardCount(1));
            String arn = client.describeStreamSummary(r -> r.streamName(name)).streamDescriptionSummary().streamARN();
            String child = null;
            try {
                child = client.registerStreamConsumer(r -> r.streamARN(arn).consumerName("child")
                        .tags(Map.of("fixture", name))).consumer().consumerARN();
                for (String target : new String[]{arn, child}) {
                    assertEquals("{}", client.getResourcePolicy(r -> r.resourceARN(target)).policy());
                    client.putResourcePolicy(r -> r.resourceARN(target).policy(SERVICE_POLICY));
                    assertEquals(SERVICE_POLICY, client.getResourcePolicy(r -> r.resourceARN(target)).policy());
                    assertThrows(InvalidArgumentException.class, () -> client.putResourcePolicy(r -> r.resourceARN(target)
                            .policy(SERVICE_POLICY.replace("Allow", "Permit"))));
                    assertEquals(SERVICE_POLICY, client.getResourcePolicy(r -> r.resourceARN(target)).policy());
                    client.putResourcePolicy(r -> r.resourceARN(target).policy(DENY));
                    assertEquals(DENY, client.getResourcePolicy(r -> r.resourceARN(target)).policy());
                    client.deleteResourcePolicy(r -> r.resourceARN(target));
                    assertEquals("{}", client.getResourcePolicy(r -> r.resourceARN(target)).policy());
                    assertThrows(ResourceNotFoundException.class, () -> client.deleteResourcePolicy(r -> r.resourceARN(target)));
                }
                // Configuration is persisted, but resource-policy data-plane evaluation is explicitly not implemented.
                client.putResourcePolicy(r -> r.resourceARN(arn).policy(DENY.replace("kinesis:GetRecords", "kinesis:PutRecord").replace("222222222222", ACCOUNT)));
                assertNotNull(client.putRecord(r -> r.streamName(name).partitionKey("key")
                        .data(SdkBytes.fromUtf8String("metadata scope"))).sequenceNumber());
            } finally {
                if (child != null) {
                    String owned = child;
                    client.deregisterStreamConsumer(r -> r.consumerARN(owned));
                    assertThrows(ResourceNotFoundException.class, () -> client.getResourcePolicy(r -> r.resourceARN(owned)));
                }
                client.deleteStream(r -> r.streamName(name));
                assertThrows(ResourceNotFoundException.class, () -> client.getResourcePolicy(r -> r.resourceARN(arn)));
            }
        }
    }

    @Test
    void nativeSdkRejectsMissingParentsAndInvalidPolicyReplacements() {
        String name = "policy-validation-" + UUID.randomUUID();
        String arn = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/" + name;
        try (KinesisClient client = AwsTestClients.create(KinesisClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertThrows(ResourceNotFoundException.class,
                    () -> client.registerStreamConsumer(r -> r.streamARN(arn).consumerName("child")));
            client.createStream(r -> r.streamName(name).shardCount(1));
            try {
                assertTrue(client.listStreamConsumers(r -> r.streamARN(arn)).consumers().isEmpty());
                client.putResourcePolicy(r -> r.resourceARN(arn).policy(SERVICE_POLICY));
                for (String invalid : new String[]{SERVICE_POLICY + " ".repeat(20 * 1024),
                        SERVICE_POLICY.replace("kinesis:GetRecords", "kinesis:*"),
                        SERVICE_POLICY.replace("\"kinesis:GetRecords\"", "[\"kinesis:GetRecords\",\"*\"]")}) {
                    assertThrows(InvalidArgumentException.class,
                            () -> client.putResourcePolicy(r -> r.resourceARN(arn).policy(invalid)));
                    assertEquals(SERVICE_POLICY, client.getResourcePolicy(r -> r.resourceARN(arn)).policy());
                }
            } finally {
                client.deleteStream(r -> r.streamName(name));
            }
        }
    }

    @Test
    void nativeClientsIsolateSameNamesAndRejectForeignFullArnSelectors() {
        String name = "policy-scope-" + UUID.randomUUID();
        try (KinesisClient first = AwsTestClients.create(KinesisClient.builder(), ACCOUNT, Region.US_EAST_1);
             KinesisClient otherAccount = AwsTestClients.create(KinesisClient.builder(), "222222222222", Region.US_EAST_1);
             KinesisClient otherRegion = AwsTestClients.create(KinesisClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            KinesisClient[] clients = {first, otherAccount, otherRegion};
            String[] arns = new String[3];
            try {
                for (int i = 0; i < clients.length; i++) {
                    clients[i].createStream(r -> r.streamName(name).shardCount(1));
                    arns[i] = clients[i].describeStreamSummary(r -> r.streamName(name)).streamDescriptionSummary().streamARN();
                    String arn = arns[i];
                    String document = SERVICE_POLICY.replace("\"Effect\"", "\"Sid\":\"scope" + i + "\",\"Effect\"");
                    clients[i].putResourcePolicy(r -> r.resourceARN(arn).policy(document));
                }
                for (int i = 0; i < clients.length; i++) {
                    KinesisClient client = clients[i];
                    for (int j = 0; j < clients.length; j++) {
                        String arn = arns[j];
                        if (i == j) {
                            assertEquals(SERVICE_POLICY.replace("\"Effect\"", "\"Sid\":\"scope" + i + "\",\"Effect\""),
                                    client.getResourcePolicy(r -> r.resourceARN(arn)).policy());
                        } else {
                            Class<? extends KinesisException> refusal = i == 2 || j == 2
                                    ? InvalidArgumentException.class : ResourceNotFoundException.class;
                            assertThrows(refusal, () -> client.getResourcePolicy(r -> r.resourceARN(arn)));
                            assertThrows(refusal, () -> client.putResourcePolicy(r -> r.resourceARN(arn).policy(DENY)));
                            assertThrows(refusal, () -> client.deleteResourcePolicy(r -> r.resourceARN(arn)));
                        }
                    }
                }
            } finally {
                for (int i = 0; i < clients.length; i++) {
                    if (arns[i] != null) {
                        clients[i].deleteStream(r -> r.streamName(name));
                    }
                }
            }
        }
    }

    @Test
    void malformedNativeMembersReturnAwsErrorsWithoutCoercingPolicyValues() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        for (String[] sample : new String[][]{
                {"{}", "InvalidArgumentException"},
                {"{\"ResourceARN\":42,\"Policy\":\"{}\"}", "SerializationException"},
                {"{\"ResourceARN\":\"arn:aws:kinesis:us-east-1:111111111111:stream/target\",\"Policy\":{}}",
                        "SerializationException"}}) {
            given().header("Authorization", auth(ACCOUNT, "kinesis"))
                    .header("X-Amz-Target", "Kinesis_20131202.PutResourcePolicy")
                    .contentType("application/x-amz-json-1.1").body(sample[0]).post("/")
                    .then().statusCode(400).body("__type", containsString(sample[1]));
        }
    }
}
