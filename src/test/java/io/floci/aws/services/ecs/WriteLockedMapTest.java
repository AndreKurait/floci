package io.floci.aws.services.ecs;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every write to the map holds the one lock the tag writers hold, so a view that could write would be a way round it:
 * the key, value and entry views are read-only, and still show what the map's own writes store.
 */
class WriteLockedMapTest {
    private Map<String, String> delegate;
    private WriteLockedMap<String, String> map;

    @BeforeEach
    void setUp() {
        delegate = new HashMap<>();
        map = new WriteLockedMap<>(delegate, new Object());
        map.put("a", "1");
        map.put("b", "2");
    }

    @Test
    void theKeyViewCannotWrite() {
        assertThrows(UnsupportedOperationException.class, () -> map.keySet().remove("a"));
        assertThrows(UnsupportedOperationException.class, () -> map.keySet().removeIf("b"::equals));
        assertThrows(UnsupportedOperationException.class, () -> map.keySet().clear());
        assertEquals(Map.of("a", "1", "b", "2"), delegate);
    }

    @Test
    void theValueViewCannotWrite() {
        assertThrows(UnsupportedOperationException.class, () -> map.values().remove("1"));
        assertThrows(UnsupportedOperationException.class, () -> map.values().removeIf("2"::equals));
        assertThrows(UnsupportedOperationException.class, () -> map.values().clear());
        assertEquals(Map.of("a", "1", "b", "2"), delegate);
    }

    @Test
    void theEntryViewAndItsEntriesAndIteratorsCannotWrite() {
        assertThrows(UnsupportedOperationException.class, () -> map.entrySet().removeIf(entry -> true));
        assertThrows(UnsupportedOperationException.class, () -> map.entrySet().clear());
        assertThrows(UnsupportedOperationException.class, () -> map.entrySet().remove(Map.entry("a", "1")));
        assertThrows(UnsupportedOperationException.class,
                () -> map.entrySet().iterator().next().setValue("changed"));
        Iterator<String> keys = map.keySet().iterator();
        keys.next();
        assertThrows(UnsupportedOperationException.class, keys::remove);
        assertEquals(Map.of("a", "1", "b", "2"), delegate);
    }

    @Test
    void theViewsStillShowWhatTheMapsOwnWritesStore() {
        map.put("c", "3");
        map.remove("a");

        assertEquals(Map.of("b", "2", "c", "3"), Map.copyOf(map));
        assertTrue(map.keySet().containsAll(List.of("b", "c")));
        assertEquals(2, map.values().size());
        assertEquals(2, map.entrySet().size());
        assertEquals("2", map.putIfAbsent("b", "other"));
        assertNull(map.putIfAbsent("d", "4"));
        assertEquals("4", map.get("d"));
    }
}
