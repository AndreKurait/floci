package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.IndexPolicy;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;
import software.amazon.awssdk.services.cloudwatchlogs.model.PutIndexPolicyResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudWatchLogsIndexPolicyIntegrationTest {
    private static final String ACCOUNT = "111111111111";
    private static final String FIRST = "{\"Fields\":[\"RequestId\"]}";
    private static final String SECOND = "{\"FieldsV2\":{\"status\":{\"type\":\"FACET\"}}}";

    @Test
    void aGroupsPolicyIsPutReplacedDescribedAndDeleted() {
        String group = "/index-policy/" + UUID.randomUUID();
        long before = System.currentTimeMillis();
        try (CloudWatchLogsClient client = client()) {
            client.createLogGroup(request -> request.logGroupName(group));
            try {
                assertTrue(client.describeIndexPolicies(request -> request.logGroupIdentifiers(group))
                        .indexPolicies().isEmpty());
                PutIndexPolicyResponse put = client.putIndexPolicy(request -> request.logGroupIdentifier(group)
                        .policyDocument(FIRST));
                assertEquals("arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + group,
                        put.indexPolicy().logGroupIdentifier());
                assertEquals(FIRST, put.indexPolicy().policyDocument());
                assertEquals("LOG_GROUP", put.indexPolicy().sourceAsString());
                assertTrue(put.indexPolicy().lastUpdateTime() >= before);
                assertNull(put.indexPolicy().policyName());

                String arn = put.indexPolicy().logGroupIdentifier();
                client.putIndexPolicy(request -> request.logGroupIdentifier(arn).policyDocument(SECOND));
                IndexPolicy held = client.describeIndexPolicies(request -> request.logGroupIdentifiers(group))
                        .indexPolicies().getFirst();
                assertEquals(SECOND, held.policyDocument());
                assertEquals(1, client.describeIndexPolicies(request -> request.logGroupIdentifiers(arn))
                        .indexPolicies().size());

                client.deleteIndexPolicy(request -> request.logGroupIdentifier(group));
                client.deleteIndexPolicy(request -> request.logGroupIdentifier(group));
                assertTrue(client.describeIndexPolicies(request -> request.logGroupIdentifiers(group))
                        .indexPolicies().isEmpty());
            } finally {
                client.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    @Test
    void aDocumentThatIsNotAPolicyAndAMissingGroupAreRefusedAsAwsDoes() {
        String group = "/index-policy/" + UUID.randomUUID();
        try (CloudWatchLogsClient client = client()) {
            assertThrows(ResourceNotFoundException.class, () -> client.putIndexPolicy(request -> request
                    .logGroupIdentifier(group).policyDocument(FIRST)));
            assertThrows(ResourceNotFoundException.class,
                    () -> client.describeIndexPolicies(request -> request.logGroupIdentifiers(group)));
            assertThrows(ResourceNotFoundException.class,
                    () -> client.deleteIndexPolicy(request -> request.logGroupIdentifier(group)));
            client.createLogGroup(request -> request.logGroupName(group));
            try {
                client.putIndexPolicy(request -> request.logGroupIdentifier(group).policyDocument(FIRST));
                assertThrows(InvalidParameterException.class, () -> client.putIndexPolicy(request -> request
                        .logGroupIdentifier(group).policyDocument("{\"Fields\":[]}")));
                assertThrows(InvalidParameterException.class, () -> client.putIndexPolicy(request -> request
                        .logGroupIdentifier(group).policyDocument("not json")));
                assertEquals(FIRST, client.describeIndexPolicies(request -> request.logGroupIdentifiers(group))
                        .indexPolicies().getFirst().policyDocument());
            } finally {
                client.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    @Test
    void onlyAStandardGroupTakesAPolicy() {
        String group = "/index-policy/" + UUID.randomUUID();
        try (CloudWatchLogsClient client = client()) {
            client.createLogGroup(request -> request.logGroupName(group).logGroupClass("INFREQUENT_ACCESS"));
            try {
                assertThrows(InvalidParameterException.class, () -> client.putIndexPolicy(request -> request
                        .logGroupIdentifier(group).policyDocument(FIRST)));
            } finally {
                client.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    private static CloudWatchLogsClient client() {
        return AwsTestClients.create(CloudWatchLogsClient.builder(), ACCOUNT, Region.US_EAST_1);
    }
}
