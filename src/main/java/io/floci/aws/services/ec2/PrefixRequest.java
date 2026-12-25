package io.floci.aws.services.ec2;

import java.util.List;

/** The prefixes a request asks for an interface: the named ones, or a number of any. */
public record PrefixRequest(List<String> named, Integer count) {

    public static final PrefixRequest NONE = new PrefixRequest(List.of(), null);

    public PrefixRequest {
        named = named == null ? List.of() : List.copyOf(named);
    }

    public boolean isEmpty() {
        return named.isEmpty() && count == null;
    }

    /** The member that asks for them, {@code member} for named ones; null for none. */
    String askedBy(String member) {
        return !named.isEmpty() ? member : count != null ? member + "Count" : null;
    }

    /** The same request for each of {@code interfaces}, together. */
    PrefixRequest times(int interfaces) {
        return count == null ? this : new PrefixRequest(named, count * interfaces);
    }
}
