package io.floci.aws.testing;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tags of a resource of a stack, beside those CloudFormation gives it itself. */
public final class StackTags {

    private StackTags() {
    }

    /**
     * {@code tags} without the three that CloudFormation gives the resource {@code logicalId} of the stack called
     * {@code stack}, all of which they must have. Another key that only AWS may give stays.
     */
    public static Map<String, String> besideOwn(String stack, String logicalId, Map<String, String> tags) {
        Map<String, String> others = new HashMap<>(tags);
        assertEquals(stack, others.remove("aws:cloudformation:stack-name"), tags::toString);
        assertEquals(logicalId, others.remove("aws:cloudformation:logical-id"), tags::toString);
        assertTrue(String.valueOf(others.remove("aws:cloudformation:stack-id")).matches(
                "arn:aws[a-z-]*:cloudformation:[a-z0-9-]+:\\d{12}:stack/" + Pattern.quote(stack) + "/[0-9a-f-]{36}"),
                tags::toString);
        return others;
    }

    /**
     * {@code tags} without those whose key only AWS may give, for a test that is not about them and does not know the
     * resource's name in its stack.
     */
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
