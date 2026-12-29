package io.floci.aws.testing;

import io.floci.aws.core.storage.AccountAwareStorageBackend;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * Tags are an authorization input, which IAM reads from the live resource: a store that refuses a tag or untag write
 * must leave every reader the tags the store holds.
 */
public final class TagCommitAssertions {

    private TagCommitAssertions() {
    }

    /** The tags a resource under test has before the first call, in a map of its own each time. */
    public static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }

    /** Makes spied stores refuse their writes, and take them again. */
    public static Consumer<Boolean> refusals(AccountAwareStorageBackend<?>... spies) {
        return refuse -> {
            for (AccountAwareStorageBackend<?> store : spies) {
                if (refuse) {
                    IllegalStateException refusal = new IllegalStateException("the store refused the write");
                    doThrow(refusal).when(store).put(any(), any());
                    doThrow(refusal).when(store).putAllAtomically(any());
                } else {
                    doCallRealMethod().when(store).put(any(), any());
                    doCallRealMethod().when(store).putAllAtomically(any());
                }
            }
        };
    }

    /**
     * A refused tag and a refused untag write leave each reader {@link #tags()}, which the resource has already, and the
     * writes after them start from those. A map a reader took before stays as it was.
     *
     * @param refuse makes the resource's store refuse its writes, or take them again
     * @param reads  each way to read the tags: the service's own answer, and what IAM reads
     */
    @SafeVarargs
    public static void assertRefusedWritesLeaveTags(Consumer<Boolean> refuse, Consumer<Map<String, String>> tag,
                                                    Consumer<List<String>> untag,
                                                    Supplier<Map<String, String>>... reads) {
        List<Map<String, String>> taken = new ArrayList<>();
        for (Supplier<Map<String, String>> read : reads) {
            taken.add(read.get());
        }
        assertRead(tags(), reads);
        refuse.accept(true);
        assertThrows(IllegalStateException.class, () -> tag.accept(Map.of("env", "dev", "extra", "x")));
        assertRead(tags(), reads);
        assertThrows(IllegalStateException.class, () -> untag.accept(List.of("owner", "env")));
        assertRead(tags(), reads);

        refuse.accept(false);
        untag.accept(List.of("owner"));
        assertRead(Map.of("env", "prod"), reads);
        tag.accept(Map.of("team", "blue"));
        assertRead(Map.of("env", "prod", "team", "blue"), reads);
        taken.forEach(before -> assertEquals(tags(), before, "a map a reader took"));
    }

    /**
     * Each write gives the stored resource, which has {@link #tags()}, a new map that nobody can change.
     *
     * @param held the map the stored resource itself holds
     */
    public static void assertWritesReplaceTheMap(Supplier<Map<String, String>> held, Consumer<Map<String, String>> tag,
                                                 Consumer<List<String>> untag) {
        Map<String, String> before = held.get();
        tag.accept(Map.of("env", "dev"));
        Map<String, String> middle = held.get();
        untag.accept(List.of("owner"));

        assertEquals(tags(), before);
        assertEquals(Map.of("owner", "platform", "env", "dev"), middle);
        assertEquals(Map.of("env", "dev"), held.get());
        assertNotSame(before, middle);
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }

    @SafeVarargs
    private static void assertRead(Map<String, String> expected, Supplier<Map<String, String>>... reads) {
        for (int i = 0; i < reads.length; i++) {
            assertEquals(expected, reads[i].get(), "reader " + i);
        }
    }
}
