package io.floci.aws.core.storage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TagCommitsTest {

    @Test
    void withAndWithoutBuildNewUnmodifiableMapsAndLeaveTheirInputAlone() {
        Map<String, String> current = new HashMap<>(Map.of("a", "1", "b", "2"));

        Map<String, String> added = TagCommits.with(current, Map.of("b", "3", "c", "4"));
        Map<String, String> removed = TagCommits.without(current, List.of("a", "missing"));

        assertEquals(Map.of("a", "1", "b", "3", "c", "4"), added);
        assertEquals(Map.of("b", "2"), removed);
        assertEquals(Map.of("a", "1", "b", "2"), current);
        assertNotSame(current, added);
        assertThrows(UnsupportedOperationException.class, () -> added.put("d", "5"));
        assertThrows(UnsupportedOperationException.class, () -> removed.remove("b"));
    }

    @Test
    void nullsStandForNoTags() {
        assertEquals(Map.of("a", "1"), TagCommits.with(null, Map.of("a", "1")));
        assertEquals(Map.of("a", "1"), TagCommits.with(Map.of("a", "1"), null));
        assertEquals(Map.of(), TagCommits.without(null, List.of("a")));
        assertEquals(Map.of("a", "1"), TagCommits.without(Map.of("a", "1"), null));
    }

    @Test
    void aTagWithoutAValueIsKept() {
        Map<String, String> noValue = new HashMap<>();
        noValue.put("flag", null);

        assertEquals(noValue, TagCommits.with(noValue, Map.of()));
        assertEquals(noValue, TagCommits.without(noValue, List.of("other")));
    }

    @Test
    void aStoreThatRefusesTheWriteGetsTheResourceBackItsPreviousTagsAndTheFailureIsRethrown() {
        Map<String, String> previous = Map.of("a", "1");
        AtomicReference<Map<String, String>> live = new AtomicReference<>(TagCommits.with(previous, Map.of("b", "2")));
        InMemoryStorage<String, String> store = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, String value) {
                throw new IllegalStateException("refused");
            }
        };

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> TagCommits.put(store, "key", "resource", previous, live::set));

        assertEquals("refused", failure.getMessage());
        assertSame(previous, live.get());
    }

    @Test
    void aStoredResourceKeepsItsNewTags() {
        Map<String, String> previous = Map.of("a", "1");
        Map<String, String> next = TagCommits.with(previous, Map.of("b", "2"));
        AtomicReference<Map<String, String>> live = new AtomicReference<>(next);
        InMemoryStorage<String, String> store = new InMemoryStorage<>();

        TagCommits.put(store, "key", "resource", previous, live::set);

        assertSame(next, live.get());
        assertEquals("resource", store.get("key").orElseThrow());
    }

    @Test
    void aCommitThroughAnyWriterRestoresThePreviousTagsWhenTheWriterThrows() {
        Map<String, String> previous = Map.of("a", "1");
        AtomicReference<Map<String, String>> live = new AtomicReference<>(TagCommits.with(previous, Map.of("b", "2")));

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> TagCommits.commit(() -> {
            throw new IllegalStateException("refused");
        }, previous, live::set));

        assertEquals("refused", failure.getMessage());
        assertSame(previous, live.get());
    }

    @Test
    void aCommitThatSucceedsKeepsTheNewTags() {
        Map<String, String> previous = Map.of("a", "1");
        Map<String, String> next = TagCommits.with(previous, Map.of("b", "2"));
        AtomicReference<Map<String, String>> live = new AtomicReference<>(next);

        TagCommits.commit(() -> { }, previous, live::set);

        assertSame(next, live.get());
    }

    private record Tag(String key, String value) {
    }

    @Test
    void aTagListAddReplacesTheTagsOfTheSameKeyAndKeepsTheOrderAndTheInputs() {
        List<Tag> current = new ArrayList<>(List.of(new Tag("a", "1"), new Tag("b", "2")));

        List<Tag> added = TagCommits.withList(current, List.of(new Tag("b", "3"), new Tag("c", "4")), Tag::key);

        assertEquals(List.of(new Tag("a", "1"), new Tag("b", "3"), new Tag("c", "4")), added);
        assertEquals(List.of(new Tag("a", "1"), new Tag("b", "2")), current);
        assertThrows(UnsupportedOperationException.class, () -> added.add(new Tag("d", "5")));
    }

    @Test
    void aTagListRemoveDropsTheNamedKeysAndNullsStandForNoTags() {
        List<Tag> current = List.of(new Tag("a", "1"), new Tag("b", "2"));

        List<Tag> removed = TagCommits.withoutList(current, List.of("a", "missing"), Tag::key);

        assertEquals(List.of(new Tag("b", "2")), removed);
        assertThrows(UnsupportedOperationException.class, () -> removed.remove(0));
        assertEquals(List.of(new Tag("a", "1")), TagCommits.withList(null, List.of(new Tag("a", "1")), Tag::key));
        assertEquals(List.of(), TagCommits.withoutList(null, List.of("a"), Tag::key));
        assertEquals(current, TagCommits.withoutList(current, null, Tag::key));
    }

    @Test
    void aStoreThatRefusesAListWriteGetsTheResourceBackItsPreviousTagList() {
        List<Tag> previous = List.of(new Tag("a", "1"));
        AtomicReference<List<Tag>> live = new AtomicReference<>(TagCommits.withList(previous, List.of(new Tag("b", "2")),
                Tag::key));
        InMemoryStorage<String, String> store = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, String value) {
                throw new IllegalStateException("refused");
            }
        };

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> TagCommits.putList(store, "key", "resource", previous, live::set));

        assertEquals("refused", failure.getMessage());
        assertSame(previous, live.get());
    }

    @Test
    void anAcceptedListWriteKeepsTheNewTagList() {
        List<Tag> previous = List.of(new Tag("a", "1"));
        List<Tag> next = TagCommits.withList(previous, List.of(new Tag("b", "2")), Tag::key);
        AtomicReference<List<Tag>> live = new AtomicReference<>(next);

        TagCommits.commitList(() -> { }, previous, live::set);

        assertSame(next, live.get());
    }
}
