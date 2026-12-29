package io.floci.aws.services.iam;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.json.JsonFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Where each statement of a policy document sits in the document's own text, which is what a
 * simulation reports for the statement that decided it.
 *
 * <p>A result's {@code Statement} carries "the row and column of the beginning of the
 * {@code Statement} in an IAM policy" and the row and column of its end. The end is the character just past the
 * statement's closing brace. The beginning depends on how the document holds its statements, as AWS's evaluation
 * suite records it. A {@code Statement} that is one object begins just past its opening brace, which is also what
 * AWS's published example shows, a brace in column 15 answered with column 16. A statement of a list begins where the
 * token before it ended: just past the bracket for the first, and just past the closing brace of the one before it for
 * every other, whatever white space and comma follow.
 *
 * <p>The positions are collected in the order the statements are parsed in, one per element of a
 * {@code Statement} array whatever that element is and one for a {@code Statement} object, so an
 * index into the parsed statements is an index into these. A document that cannot be read this far
 * carries no positions, which is what a document that fails to parse contributes to a decision
 * anyway.
 */
final class PolicyStatementPositions {

    private static final JsonFactory FACTORY = JsonFactory.builder()
            .build();

    /**
     * One statement's place in its document, as the two positions a result reports.
     */
    record Span(int startLine, int startColumn, int endLine, int endColumn) {
    }

    private PolicyStatementPositions() {
    }

    /** Every statement's span, in the order the document lists them, or empty for one unreadable this far. */
    static List<Span> of(String document) {
        if (document == null || document.isBlank()) {
            return List.of();
        }
        try (JsonParser parser = FACTORY.createParser(document)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return List.of();
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String element = parser.currentName();
                JsonToken value = parser.nextToken();
                if (!"Statement".equals(element)) {
                    parser.skipChildren();
                    continue;
                }
                return statementSpans(parser, value);
            }
            return List.of();
        } catch (IOException | JacksonException e) {
            return List.of();
        }
    }

    private static List<Span> statementSpans(JsonParser parser, JsonToken value) throws IOException {
        TokenStreamLocation start = parser.currentLocation();
        if (value == JsonToken.START_OBJECT) {
            return List.of(span(parser, start));
        }
        if (value != JsonToken.START_ARRAY) {
            return List.of();
        }
        List<Span> spans = new ArrayList<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            spans.add(span(parser, start));
            start = parser.currentLocation();
        }
        return List.copyOf(spans);
    }

    /** The span from {@code start} to just past the value the parser has entered, which it reads to its end. */
    private static Span span(JsonParser parser, TokenStreamLocation start) throws IOException {
        parser.skipChildren();
        TokenStreamLocation end = parser.currentLocation();
        return new Span(start.getLineNr(), start.getColumnNr(), end.getLineNr(), end.getColumnNr());
    }
}
