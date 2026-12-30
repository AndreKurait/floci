package io.floci.aws.testing;

import java.util.List;

/** An operator a user makes in {@code public} of a PostgreSQL database, which notes that it was called. */
public final class PostgresOperatorProbe {

    /** Says whether the operator was called. */
    public static final String CALLED_SQL = "SELECT is_called FROM public.operator_calls";

    private PostgresOperatorProbe() {
    }

    /** The statements that make {@code operator} for a {@code name} and a {@code rightType}; it is always true. */
    public static List<String> statements(String operator, String rightType) {
        return List.of("CREATE SEQUENCE public.operator_calls",
                "CREATE FUNCTION public.noted(name, " + rightType + ") RETURNS boolean LANGUAGE sql AS "
                        + "'SELECT nextval(''public.operator_calls'') > 0'",
                "CREATE OPERATOR public." + operator + " (LEFTARG = name, RIGHTARG = " + rightType
                        + ", FUNCTION = public.noted)");
    }
}
