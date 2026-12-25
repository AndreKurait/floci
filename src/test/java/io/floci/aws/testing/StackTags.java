package io.floci.aws.testing;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The tags of a resource of a stack, for a test that is not about those CloudFormation gives it itself. */
public final class StackTags {

    private StackTags() {
    }

    /** {@code tags} without those whose key only AWS may give. */
    public static Map<String, String> others(Map<String, String> tags) {
        Map<String, String> others = new HashMap<>(tags);
        others.keySet().removeIf(StackTags::isReserved);
        return others;
    }

    /** As above, for tags that say their key with {@code key}, in the order they are in. */
    public static <T> List<T> others(List<T> tags, Function<? super T, String> key) {
        return tags.stream().filter(tag -> !isReserved(key.apply(tag))).toList();
    }

    private static boolean isReserved(String key) {
        return key.startsWith("aws:");
    }
}
