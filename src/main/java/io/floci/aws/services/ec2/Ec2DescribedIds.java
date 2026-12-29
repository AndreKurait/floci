package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * What a describe action answers when it names an ID that is not there: AWS refuses the request and names the first
 * such ID, in the order of the request. A filter only narrows what was named, so an ID that is there and that a filter
 * leaves out is no error. AWS's evaluation suite records it, with the code and text of each action
 * (https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/ec2).
 */
final class Ec2DescribedIds {

    private Ec2DescribedIds() {
    }

    /** What {@code lookup} finds of {@code ids} under {@code filters}, refused when one of the IDs is not there. */
    static <T> List<T> describe(List<String> ids, List<Map.Entry<String, List<String>>> filters,
                                Function<List<Map.Entry<String, List<String>>>, List<T>> lookup,
                                Function<T, String> idOf, Function<String, AwsException> absent) {
        List<T> admitted = lookup.apply(filters);
        if (!ids.isEmpty()) {
            List<T> named = filters.isEmpty() ? admitted : lookup.apply(List.of());
            requireEach(ids, named.stream().map(idOf).toList(), absent);
        }
        return admitted;
    }

    /** Refuses the first of {@code named} that is not among {@code present}. */
    static void requireEach(List<String> named, Collection<String> present, Function<String, AwsException> absent) {
        Set<String> found = new HashSet<>(present);
        for (String id : named) {
            if (!found.contains(id)) {
                throw absent.apply(id);
            }
        }
    }

    /** The refusal with {@code code} and {@code text}, in which {@code %s} stands for the ID. */
    static Function<String, AwsException> absent(String code, String text) {
        return id -> new AwsException(code, text.formatted(id), 400);
    }
}
