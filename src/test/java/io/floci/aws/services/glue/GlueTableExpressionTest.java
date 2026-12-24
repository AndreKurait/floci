package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Each expected answer is what AWS Glue gave for these five tables. */
class GlueTableExpressionTest {

    private static final List<String> TABLES = List.of("old_sales", "orders", "s", "sales", "sales_2020");

    @ParameterizedTest(name = "{0} finds {1}")
    @CsvSource(textBlock = """
            *;              old_sales orders s sales sales_2020
            **;             old_sales orders s sales sales_2020
            sales*;         sales sales_2020
            *sales;         old_sales sales
            *sales*;        old_sales sales sales_2020
            s*;             s sales sales_2020
            sal*es;         sales
            sales|orders;   orders sales
            sales*|orders;  orders sales sales_2020
            *|orders;       old_sales orders s sales sales_2020
            .*;             old_sales orders s sales sales_2020
            ..*;            old_sales orders sales sales_2020
            sal.*;          sales sales_2020
            sales.*;        sales_2020
            .*sales.*;
            .;              s
            .{5};           sales
            s.les;          sales
            sales?;         sales
            sales+;         sales
            sale[s];        sales
            sales_....;     sales_2020
            sales_\\d+;     sales_2020
            ^sales$;        sales
            (?i)SALES;      sales
            sales;          sales
            SALES;
            sal;
            |;
            %;
            """, delimiter = ';')
    void findsTheTablesThatAwsGlueFinds(String expression, String found) {
        GlueTableExpression compiled = GlueTableExpression.compile(expression);

        assertEquals(found == null ? List.of() : Arrays.asList(found.split(" ")),
                TABLES.stream().filter(compiled::matches).toList());
    }

    /** The last one because {@code |} divides it first. */
    @ParameterizedTest
    @ValueSource(strings = {"+", "?", "(sales", "(s|o)*"})
    void refusesWhatAwsGlueRefuses(String expression) {
        AwsException refused = assertThrows(AwsException.class, () -> GlueTableExpression.compile(expression));
        assertEquals("InvalidInputException", refused.getErrorCode());
    }

    @Test
    void noExpressionIsNoFilter() {
        assertNull(GlueTableExpression.compile(""));
        assertNull(GlueTableExpression.compile(null));
    }
}
