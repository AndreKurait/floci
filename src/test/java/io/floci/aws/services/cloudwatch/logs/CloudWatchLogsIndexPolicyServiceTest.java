package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudWatchLogsIndexPolicyServiceTest {
    private static final String GROUP = "/index/unit";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:logs:us-east-1:111111111111:log-group:" + GROUP;
    private static final String FIRST = "{\"Fields\":[\"RequestId\"]}";
    private static final String SECOND = "{\"Fields\":[\"userAgent\"],\"FieldsV2\":{\"status\":{\"type\":\"FACET\"}}}";

    private final AtomicLong time = new AtomicLong(100);
    private final CloudWatchLogsService logs = service();

    @Test
    void aPutPolicyIsDescribedWithTheTimeItWasPutAndTheGroupsArn() {
        logs.createLogGroup(GROUP, null, null, REGION);
        CloudWatchLogsService.IndexPolicy put = logs.putIndexPolicy(GROUP, FIRST, REGION);
        assertEquals(new CloudWatchLogsService.IndexPolicy(ARN, 100, FIRST), put);
        assertEquals(List.of(put), logs.describeIndexPolicies(GROUP, REGION));
        assertEquals(List.of(put), logs.describeIndexPolicies(ARN, REGION));
    }

    @Test
    void aSecondPutReplacesTheFirstAndTakesTheNewTime() {
        logs.createLogGroup(GROUP, null, null, REGION);
        logs.putIndexPolicy(GROUP, FIRST, REGION);
        time.set(200);
        logs.putIndexPolicy(ARN, SECOND, REGION);
        assertEquals(List.of(new CloudWatchLogsService.IndexPolicy(ARN, 200, SECOND)),
                logs.describeIndexPolicies(GROUP, REGION));
    }

    @Test
    void aGroupWithoutAPolicyHasNoneAndDeletingOneIsNotAnError() {
        logs.createLogGroup(GROUP, null, null, REGION);
        assertTrue(logs.describeIndexPolicies(GROUP, REGION).isEmpty());
        logs.deleteIndexPolicy(GROUP, REGION);
        logs.putIndexPolicy(GROUP, FIRST, REGION);
        logs.deleteIndexPolicy(ARN, REGION);
        assertTrue(logs.describeIndexPolicies(GROUP, REGION).isEmpty());
        logs.deleteIndexPolicy(GROUP, REGION);
        assertTrue(logs.describeIndexPolicies(GROUP, REGION).isEmpty());
    }

    @Test
    void aMissingGroupIsNotFoundByEveryOperation() {
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> logs.putIndexPolicy(GROUP, FIRST, REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> logs.describeIndexPolicies(GROUP, REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> logs.deleteIndexPolicy(GROUP, REGION)).getErrorCode());
    }

    @Test
    void onlyAStandardGroupTakesAPolicy() {
        logs.createLogGroup(GROUP, null, null, false, null, "INFREQUENT_ACCESS", REGION);
        AwsException refused = assertThrows(AwsException.class, () -> logs.putIndexPolicy(GROUP, FIRST, REGION));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertTrue(logs.describeIndexPolicies(GROUP, REGION).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "\"Fields\"", "{", "{} ", "{}", "{\"Fields\":[]}", "{\"Fields\":\"a\"}",
            "{\"Fields\":[\"\"]}", "{\"Fields\":[1]}", "{\"FieldsV2\":[]}", "{\"FieldsV2\":{\"a\":{}}}",
            "{\"FieldsV2\":{\"a\":{\"type\":\"OTHER\"}}}", "{\"FieldsV2\":{\"a\":\"FACET\"}}",
            "{\"Fields\":[\"a\"],\"FieldsV2\":{\"a\":{\"type\":\"FACET\"}}}",
            "{\"Fields\":[\"a\"]} {\"Fields\":[\"b\"]}"})
    void aDocumentThatIsNotAFieldIndexPolicyIsRefusedAndTheOneHeldStays(String document) {
        logs.createLogGroup(GROUP, null, null, REGION);
        CloudWatchLogsService.IndexPolicy held = logs.putIndexPolicy(GROUP, FIRST, REGION);
        time.set(300);
        AwsException refused = assertThrows(AwsException.class, () -> logs.putIndexPolicy(GROUP, document, REGION));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(List.of(held), logs.describeIndexPolicies(GROUP, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Fields\":[\"a\"]}", "{\"FieldsV2\":{\"a\":{\"type\":\"FIELD_INDEX\"}}}",
            "{\"Fields\":[\"a\",\"b\"],\"FieldsV2\":{\"c\":{\"type\":\"FACET\"}}}"})
    void aDocumentOfFieldsOrFieldsV2OrBothIsTaken(String document) {
        logs.createLogGroup(GROUP, null, null, REGION);
        assertEquals(document, logs.putIndexPolicy(GROUP, document, REGION).policyDocument());
    }

    @Test
    void aDocumentOverTheLimitIsRefused() {
        logs.createLogGroup(GROUP, null, null, REGION);
        String longest = "{\"Fields\":[\"" + "a".repeat(FieldIndexPolicyDocument.MAX_LENGTH - 15) + "\"]}";
        assertEquals(FieldIndexPolicyDocument.MAX_LENGTH, longest.length());
        logs.putIndexPolicy(GROUP, longest, REGION);
        assertThrows(AwsException.class, () -> logs.putIndexPolicy(GROUP, longest + " ", REGION));
    }

    @Test
    void theRequirementOfADocumentIsTheSameWithoutAGroup() {
        CloudWatchLogsService.requireIndexPolicyDocument(FIRST);
        assertThrows(AwsException.class, () -> CloudWatchLogsService.requireIndexPolicyDocument("{}"));
        assertThrows(AwsException.class, () -> CloudWatchLogsService.requireIndexPolicyDocument(null));
    }

    @Test
    void aPolicyGoesWithItsGroupAndANewGroupOfTheNameStartsWithoutOne() {
        logs.createLogGroup(GROUP, null, null, REGION);
        logs.putIndexPolicy(GROUP, FIRST, REGION);
        logs.deleteLogGroup(GROUP, REGION);
        logs.createLogGroup(GROUP, null, null, REGION);
        assertTrue(logs.describeIndexPolicies(GROUP, REGION).isEmpty());
    }

    @Test
    void aPolicyOfOneGroupIsNotThatOfAnother() {
        logs.createLogGroup(GROUP, null, null, REGION);
        logs.createLogGroup(GROUP + "-other", null, null, REGION);
        logs.putIndexPolicy(GROUP, FIRST, REGION);
        assertTrue(logs.describeIndexPolicies(GROUP + "-other", REGION).isEmpty());
        logs.deleteIndexPolicy(GROUP + "-other", REGION);
        assertEquals(1, logs.describeIndexPolicies(GROUP, REGION).size());
    }

    private CloudWatchLogsService service() {
        return new CloudWatchLogsService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 1000, 1000,
                new RegionResolver(REGION, "111111111111"), 0, time::get, null, null, new InMemoryStorage<>());
    }
}
