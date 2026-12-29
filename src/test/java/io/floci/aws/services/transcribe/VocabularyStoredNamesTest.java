package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.transcribe.model.VocabularyInfo;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Vocabularies an older Floci stored under names that AWS, and Floci now, refuses. */
class VocabularyStoredNamesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";

    private final InMemoryStorage<String, VocabularyInfo> stored = new InMemoryStorage<>();
    private TranscribeService transcribe;
    private TranscribeJsonHandler handler;

    @BeforeEach
    void setUp() {
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(regions.getRegion()).thenReturn(REGION);
        when(regions.getDefaultAccountId()).thenReturn(ACCOUNT);
        when(regions.getDefaultRegion()).thenReturn(REGION);
        VocabularyService vocabularies = VocabularyServiceFixture.service(new InMemoryStorageFactory(ACCOUNT)
                .withStore("transcribe-vocabularies.json", new AccountAwareStorageBackend<>(stored, null, ACCOUNT)),
                regions);
        transcribe = new TranscribeService(regions, vocabularies);
        handler = new TranscribeJsonHandler(transcribe, vocabularies, JacksonConfig.jsonMapper());
    }

    @ParameterizedTest
    @MethodSource("oldNames")
    void aStoredNameAwsRefusesIsReadAndDeletedButNotUpdatedOrCreated(String name) {
        for (String key : List.of(ACCOUNT + "/" + REGION + "/" + name, ACCOUNT + "/" + name, name)) {
            stored.put(key, vocabulary(name));

            assertEquals(name, call("GetVocabulary", name).path("VocabularyName").asString());
            assertRefusedAsAnUnknownName("UpdateVocabulary", name);
            assertRefusedAsAnUnknownName("CreateVocabulary", name);

            call("DeleteVocabulary", name);
            assertTrue(stored.keys().isEmpty(), () -> "left: " + stored.keys());
            assertRefusedAsAnUnknownName("GetVocabulary", name);
            assertRefusedAsAnUnknownName("DeleteVocabulary", name);
        }
    }

    @ParameterizedTest
    @MethodSource("oldNames")
    void anOldEntryIsListedBeforeAnyCallNamesIt(String name) {
        String elsewhere = ACCOUNT + "/eu-west-1/terms";
        String theirs = OTHER_ACCOUNT + "/" + name;
        for (String key : List.of(ACCOUNT + "/" + REGION + "/" + name, ACCOUNT + "/" + name, name)) {
            stored.clear();
            stored.put(key, vocabulary(name));
            stored.put(elsewhere, vocabulary("terms"));
            stored.put(theirs, vocabulary(name));

            assertEquals(List.of(name), listed());
            assertEquals(List.of(name), listed());

            assertEquals(Set.of(ACCOUNT + "/" + REGION + "/" + name, elsewhere, theirs), stored.keys());
        }
    }

    private List<String> listed() {
        List<String> names = new ArrayList<>();
        JacksonConfig.jsonMapper().valueToTree(handler.handle("ListVocabularies", request("ListVocabularies", Map.of()))
                .getEntity()).path("Vocabularies").forEach(vocabulary ->
                        names.add(vocabulary.path("VocabularyName").asString()));
        return names;
    }

    static Stream<String> oldNames() {
        return Stream.of("old name", "team/terms", "Wörter", "a*", "n".repeat(201));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetVocabulary", "DeleteVocabulary", "GetMedicalVocabulary", "DeleteMedicalVocabulary",
            "GetVocabularyFilter", "DeleteVocabularyFilter"})
    void aRequestThatNamesNoStoredVocabularyIsCheckedAgainstTheModel(String action) {
        stored.put(ACCOUNT + "/" + REGION + "/null", vocabulary("null"));
        stored.put(ACCOUNT + "/" + REGION + "/7", vocabulary("7"));

        assertRefusedAsAnUnknownName(action, "no such name");
        assertRefusal("BadRequestException", action, Map.of());
        assertRefusal("SerializationException", action, Map.of(member(action), 7));
        assertEquals(2, stored.keys().size());
    }

    @Test
    void anEntryIsFoundOnlyUnderTheNameAndAccountItWasStoredFor() {
        String elsewhere = ACCOUNT + "/eu-west-1/terms";
        String theirs = OTHER_ACCOUNT + "/eu-west-1/terms";
        String theirOld = OTHER_ACCOUNT + "/terms";
        Stream.of(elsewhere, theirs, theirOld).forEach(key -> stored.put(key, vocabulary("terms")));

        for (String name : List.of("eu-west-1/terms", elsewhere, theirs, theirOld)) {
            assertRefusedAsAnUnknownName("GetVocabulary", name);
            assertRefusedAsAnUnknownName("DeleteVocabulary", name);
            String arn = "arn:aws:transcribe:us-east-1:" + ACCOUNT + ":vocabulary/" + name;
            assertEquals("BadRequestException", assertThrows(AwsException.class,
                    () -> transcribe.listTagsForResource(arn)).getErrorCode());
            assertThrows(AwsException.class, () -> transcribe.tagResource(arn, Map.of("team", "red")));
        }

        assertEquals(List.of(elsewhere, theirs, theirOld).stream().sorted().toList(),
                stored.keys().stream().sorted().toList());
        stored.keys().forEach(key -> assertEquals(vocabulary("terms"), stored.get(key).orElseThrow()));
    }

    @Test
    void aNewVocabularyDoesNotReplaceAnOldOneStoredUnderItsKey() {
        String old = REGION + "/terms";
        stored.put(ACCOUNT + "/" + old, vocabulary(old));

        assertRefusal("ConflictException", "CreateVocabulary", Map.of("VocabularyName", "terms"));

        assertEquals(old, call("GetVocabulary", old).path("VocabularyName").asString());
        assertEquals(List.of(vocabulary(old)), stored.scan(key -> true));
    }

    private void assertRefusedAsAnUnknownName(String action, String name) {
        AwsException refused = assertRefusal("BadRequestException", action, Map.of(member(action), name));
        assertTrue(refused.getMessage().contains("failed to satisfy constraint"), refused.getMessage());
    }

    private AwsException assertRefusal(String code, String action, Map<String, Object> members) {
        AwsException refused = assertThrows(AwsException.class, () -> handler.handle(action, request(action, members)),
                () -> action + " " + members);
        assertEquals(code, refused.getErrorCode());
        return refused;
    }

    private JsonNode call(String action, String name) {
        return JacksonConfig.jsonMapper().valueToTree(
                handler.handle(action, request(action, Map.of(member(action), name))).getEntity());
    }

    /** A request that is valid but for {@code members}. */
    private static JsonNode request(String action, Map<String, Object> members) {
        Map<String, Object> request = action.startsWith("Create") || action.startsWith("Update")
                ? Map.of("LanguageCode", "en-US", "Phrases", List.of("Los-Angeles"), member(action),
                        members.get(member(action)))
                : members;
        return JacksonConfig.jsonMapper().valueToTree(request);
    }

    private static String member(String action) {
        return action.endsWith("Filter") ? "VocabularyFilterName" : "VocabularyName";
    }

    /** As it was stored before Floci kept the text of a vocabulary. */
    private static VocabularyInfo vocabulary(String name) {
        return new VocabularyInfo(name, "en-US", "READY", 1.0, null, null, null, null, null);
    }
}
