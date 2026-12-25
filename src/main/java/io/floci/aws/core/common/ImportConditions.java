package io.floci.aws.core.common;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The condition keys a request holds by what the definition it imports says of the methods, routes and authorizers it
 * makes, which no member the table of condition keys reads carries. A service reads the definition as its import does,
 * so a request is checked on what it makes.
 */
public interface ImportConditions {

    /**
     * The keys a request for {@code operation}, as {@code <namespace>:<Operation>}, in {@code region} holds, empty for
     * an operation that imports no definition of this service and for a definition the import refuses.
     *
     * @param body      reads the request's body, asked only for an operation of this service
     * @param parameter the value the request's path or query string gives a parameter, null where it gives none
     */
    Map<String, List<String>> importConditions(String operation, Supplier<String> body, String region,
                                               UnaryOperator<String> parameter);
}
