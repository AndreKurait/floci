package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.guardduty.GuardDutyListService.Kind;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class GuardDutyListServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FILTER = """
            {"name": "%s", "findingCriteria": {"criterion": {"severity": {"gte": 4}, "type": {"eq": ["a"]}}}%s}""";
    private static final String LIST = """
            {"name": "list", "format": "TXT", "location": "s3://bucket/list.txt", "activate": true%s}""";

    private final GuardDutyService guardDuty = new GuardDutyService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), mock(IamService.class));
    private final GuardDutyListService lists = new GuardDutyListService(guardDuty);
    private String detector;

    @BeforeEach
    void detector() {
        detector = guardDuty.createDetector(REGION, ACCOUNT, json("{\"enable\": true}")).getId();
    }

    @Test
    void filtersAreListedByRankAndKeepWhatAnUpdateDoesNotName() {
        create(Kind.FILTER, FILTER.formatted("second", ""));
        create(Kind.FILTER, FILTER.formatted("third", ", \"action\": \"ARCHIVE\", \"description\": \"kept\""));
        create(Kind.FILTER, FILTER.formatted("first", ", \"rank\": 1"));
        ObjectNode third = lists.get(Kind.FILTER, REGION, detector, "third");
        assertEquals(2, third.path("rank").intValue());

        lists.update(Kind.FILTER, REGION, detector, "third", json("{\"rank\": 9}"));
        assertEquals("ARCHIVE", lists.get(Kind.FILTER, REGION, detector, "third").path("action").stringValue());
        assertEquals("kept", lists.get(Kind.FILTER, REGION, detector, "third").path("description").stringValue());
        GuardDutyService.Page<String> page = lists.list(Kind.FILTER, REGION, detector, "2", null);
        assertEquals("third", lists.list(Kind.FILTER, REGION, detector, "2", page.nextToken()).items().getFirst());
        assertRefused(() -> create(Kind.FILTER, FILTER.formatted("third", "")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"name\": \"a\", \"findingCriteria\": {\"criterion\": {}}}",
            "{\"name\": \"none\"}",
            "{\"name\": \"no-criterion\", \"findingCriteria\": {}}",
            "{\"name\": \"rank\", \"rank\": 101, \"findingCriteria\": {\"criterion\": {}}}",
            "{\"name\": \"action\", \"action\": \"DROP\", \"findingCriteria\": {\"criterion\": {}}}",
            "{\"name\": \"like\", \"findingCriteria\": {\"criterion\": {\"type\": {\"like\": [\"a\"]}}}}",
            "{\"name\": \"text\", \"findingCriteria\": {\"criterion\": {\"severity\": {\"gte\": \"4\"}}}}"})
    void aFilterWithInvalidSettingsIsNotKept(String request) {
        assertRefused(() -> create(Kind.FILTER, request));
        assertEquals(List.of(), lists.list(Kind.FILTER, REGION, detector, null, null).items());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"format\": \"CSV\"", "\"location\": \"bucket/list.txt\"", "\"activate\": \"yes\"",
            "\"expectedBucketOwner\": \"me\"", "\"name\": \" \"", "\"activate\": null"})
    void aListWithInvalidSettingsIsNotKept(String member) {
        ObjectNode request = (ObjectNode) json(LIST.formatted(""));
        request.setAll((ObjectNode) json("{" + member + "}"));
        assertRefused(() -> lists.create(Kind.IP_SET, REGION, ACCOUNT, detector, request));
        assertEquals(List.of(), lists.list(Kind.IP_SET, REGION, detector, null, null).items());
    }

    @Test
    void aRepeatedClientTokenGivesTheListItMade() {
        String token = LIST.formatted(", \"clientToken\": \"once\"");
        String first = create(Kind.THREAT_INTEL_SET, token).path("id").stringValue();
        assertEquals(first, create(Kind.THREAT_INTEL_SET, token).path("id").stringValue());
        create(Kind.THREAT_INTEL_SET, LIST.formatted(""));
        assertEquals(2, lists.list(Kind.THREAT_INTEL_SET, REGION, detector, null, null).items().size());
        assertEquals(List.of(), lists.list(Kind.IP_SET, REGION, detector, null, null).items());
    }

    @Test
    void anEarlierStateComesBackWithoutTouchingTheTags() {
        ObjectNode before = create(Kind.TRUSTED_ENTITY_SET, LIST.formatted(", \"tags\": {\"stage\": \"old\"}"));
        String id = before.path("id").stringValue();
        String arn = before.path("arn").stringValue();
        lists.update(Kind.TRUSTED_ENTITY_SET, REGION, detector, id, json("{\"activate\": false, \"name\": \"new\"}"));
        assertEquals("INACTIVE", lists.get(Kind.TRUSTED_ENTITY_SET, REGION, detector, id).path("status")
                .stringValue());
        guardDuty.tagResource(arn, Map.of("stage", "new"));

        lists.restore(Kind.TRUSTED_ENTITY_SET, REGION, detector, before);
        ObjectNode restored = lists.get(Kind.TRUSTED_ENTITY_SET, REGION, detector, id);
        assertEquals("ACTIVE", restored.path("status").stringValue());
        assertEquals("list", restored.path("name").stringValue());
        assertEquals(Map.of("stage", "new"), guardDuty.listTags(arn));
    }

    @Test
    void filtersAndListsGoWithTheirDetector() {
        String id = create(Kind.THREAT_ENTITY_SET, LIST.formatted("")).path("id").stringValue();
        create(Kind.FILTER, FILTER.formatted("filter", ""));
        assertFalse(guardDuty.items().keys().isEmpty());
        guardDuty.deleteDetector(REGION, detector);
        assertEquals(0, guardDuty.items().keys().size());
        assertRefused(() -> lists.get(Kind.THREAT_ENTITY_SET, REGION, detector, id));
        assertRefused(() -> create(Kind.THREAT_ENTITY_SET, LIST.formatted("")));
    }

    private ObjectNode create(Kind kind, String request) {
        return lists.create(kind, REGION, ACCOUNT, detector, json(request));
    }

    private static void assertRefused(Executable call) {
        assertEquals("BadRequestException", assertThrows(AwsException.class, call).getErrorCode());
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
