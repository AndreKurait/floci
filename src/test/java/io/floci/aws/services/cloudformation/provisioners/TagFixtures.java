package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** The tags of a resource in a unit test: those the stack gave it, for a test without a template before, and live ones. */
public final class TagFixtures {

    private TagFixtures() {
    }

    /** Records that an earlier update of the stack gave {@code resource} the tags with {@code keys}. */
    public static void gave(StackResource resource, String... keys) {
        MovedTags.record(resource, Arrays.stream(keys).collect(Collectors.toMap(Function.identity(), key -> "")));
    }

    /** The answer of a call that takes the tags with the keys it is given from {@code live}. */
    public static Answer<Void> takenFrom(Map<String, String> live) {
        return invocation -> {
            argument(invocation, Collection.class).forEach(key -> live.remove(key));
            return null;
        };
    }

    /** The answer of a call that adds the tags it is given to {@code live}. */
    @SuppressWarnings("unchecked")
    public static Answer<Void> addedTo(Map<String, String> live) {
        return invocation -> {
            live.putAll(argument(invocation, Map.class));
            return null;
        };
    }

    private static <T> T argument(InvocationOnMock invocation, Class<T> type) {
        return Arrays.stream(invocation.getArguments()).filter(type::isInstance).map(type::cast)
                .findFirst().orElseThrow();
    }
}
