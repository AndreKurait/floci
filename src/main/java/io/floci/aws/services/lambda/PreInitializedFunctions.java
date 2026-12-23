package io.floci.aws.services.lambda;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The functions {@code floci.services.lambda.pre-initialized-functions} names, each with the number of environments that
 * are to wait for its calls. An entry is {@code NAME[:QUALIFIER][=COUNT]}, where {@code *} stands for any part of a name.
 */
final class PreInitializedFunctions {

    static final PreInitializedFunctions NONE = new PreInitializedFunctions(List.of());

    private record Entry(Pattern name, int environments) {}

    private final List<Entry> entries;

    private PreInitializedFunctions(List<Entry> entries) {
        this.entries = entries;
    }

    static PreInitializedFunctions of(List<String> configured) {
        return new PreInitializedFunctions(configured.stream().map(String::strip).filter(entry -> !entry.isEmpty())
                .map(PreInitializedFunctions::entry).toList());
    }

    private static Entry entry(String configured) {
        int equals = configured.lastIndexOf('=');
        String name = (equals < 0 ? configured : configured.substring(0, equals)).strip();
        int environments;
        try {
            environments = equals < 0 ? 1 : Integer.parseInt(configured.substring(equals + 1).strip());
        } catch (NumberFormatException e) {
            environments = 0;
        }
        if (name.isEmpty() || environments < 1) {
            throw new IllegalArgumentException("floci.services.lambda.pre-initialized-functions takes entries of the form "
                    + "NAME[:QUALIFIER][=COUNT] with a count of at least 1; received " + configured);
        }
        return new Entry(Pattern.compile(Arrays.stream(name.split("\\*", -1)).map(Pattern::quote)
                .collect(Collectors.joining("[^:]*"))), environments);
    }

    /**
     * How many environments are to wait for calls that name the function this way, which the first matching entry says.
     *
     * @param qualifier the version or alias of the call, or null for a call without one
     */
    int environments(String functionName, String qualifier) {
        String name = qualifier == null ? functionName : functionName + ":" + qualifier;
        return entries.stream().filter(entry -> entry.name().matcher(name).matches()).findFirst()
                .map(Entry::environments).orElse(0);
    }
}
