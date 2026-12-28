package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Every entry of the lists a request's structures hold is read alone, with what is around it. */
class NestedEntriesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<String> ENTRIES = List.of("single", "pod", "pod.containers.*", "pod.init.*",
            "nodes.ranges.*", "nodes.ranges.*.single", "nodes.ranges.*.pod", "nodes.ranges.*.pod.containers.*");

    @Test
    void anEntryIsReadWithWhatIsAroundItAndNoOther() {
        assertEach("""
                {"name":"j","pod":{"space":"s","containers":[{"i":1},{"i":2}],"init":[{"i":3}]}}""",
                """
                {"name":"j","pod":{"space":"s","containers":[{"i":1}]}}""",
                """
                {"name":"j","pod":{"space":"s","containers":[{"i":2}]}}""",
                """
                {"name":"j","pod":{"space":"s","init":[{"i":3}]}}""");
    }

    @Test
    void anEntryThatHoldsEntriesIsReadWithEachOfThem() {
        assertEach("""
                {"nodes":{"main":0,"ranges":[{"n":0,"container":{"i":1}},
                                             {"n":1,"pod":{"containers":[{"i":2},{"i":3}]}},{"n":2,"pod":{}}]}}""",
                """
                {"nodes":{"main":0,"ranges":[{"n":0,"container":{"i":1}}]}}""",
                """
                {"nodes":{"main":0,"ranges":[{"n":1,"pod":{"containers":[{"i":2}]}}]}}""",
                """
                {"nodes":{"main":0,"ranges":[{"n":1,"pod":{"containers":[{"i":3}]}}]}}""",
                """
                {"nodes":{"main":0,"ranges":[{"n":2,"pod":{}}]}}""");
    }

    /** One that gives less isn't read with what another says, whichever of them its service takes. */
    @Test
    void aStructureBesideAListIsAnEntryOfItsOwn() {
        assertEach("""
                {"name":"j","single":{"i":1},"pod":{"space":"s"},"nodes":{"ranges":[
                    {"n":0,"single":{"i":2},"pod":{"space":"t","containers":[{"i":3}]}}]}}""",
                """
                {"name":"j","single":{"i":1}}""",
                """
                {"name":"j","pod":{"space":"s"}}""",
                """
                {"name":"j","nodes":{"ranges":[{"n":0,"single":{"i":2}}]}}""",
                """
                {"name":"j","nodes":{"ranges":[{"n":0,"pod":{"space":"t","containers":[{"i":3}]}}]}}""");
        assertEach("{\"single\":{},\"pod\":{\"containers\":[]}}", "{\"single\":{}}", "{\"pod\":{\"containers\":[]}}");
    }

    /** What its service refuses for its form is in every reading, so that a check still sees it. */
    @Test
    void aValueThatIsNoListStays() {
        assertEach("""
                {"pod":{"containers":{"i":1},"init":[{"i":2},"text"]}}""",
                """
                {"pod":{"containers":{"i":1},"init":[{"i":2}]}}""",
                """
                {"pod":{"containers":{"i":1},"init":["text"]}}""");
        assertEach("{\"pod\":{\"containers\":{\"i\":1}}}", "{\"pod\":{\"containers\":{\"i\":1}}}");
        assertEach("{\"pod\":[1],\"nodes\":\"text\"}");
    }

    @Test
    void aRequestWithoutEntriesHasNone() {
        assertEach("{\"container\":{\"i\":1},\"nodes\":{\"ranges\":[]}}");
        assertEquals(List.of(), NestedEntries.each(null, ENTRIES));
        assertEquals(List.of(), NestedEntries.each(MAPPER.readTree("{\"pod\":{\"containers\":[1]}}"), List.of()));
    }

    private static void assertEach(String request, String... expected) {
        JsonNode body = MAPPER.readTree(request);
        JsonNode before = body.deepCopy();
        assertEquals(Stream.of(expected).map(MAPPER::readTree).toList(), NestedEntries.each(body, ENTRIES));
        assertEquals(before, body);
    }
}
