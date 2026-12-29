package io.floci.aws.services.iam;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Where a statement sits in its document, against the positions AWS publishes and records for the same text.
 *
 * <p>The first case is AWS's own example for {@code SimulatePrincipalPolicy}: that request supplies
 * the document spelled here, and the response it publishes reports the statement at
 * {@code StartPosition} line 3, column 16 and {@code EndPosition} line 7, column 4, each the character just past the
 * brace. The statements of a list begin where the token before them ended, as AWS's evaluation suite records in
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/wire/iam/simulate-custom-policy-unparseable-condition-value-never-matches.json">
 * its simulation of an allow and a deny</a>, whose document is spelled here, too.
 */
class PolicyStatementPositionsTest {

    /** AWS's own example document, spelled as its published request supplies it. */
    private static final String PUBLISHED_EXAMPLE = """
            {
              "Version":"2012-10-17",
              "Statement":{
                "Effect":"Allow",
                "Action":"s3:PutObject",
                "Resource":"arn:aws:s3:::my-test-bucket"
              }
            }""";

    @Test
    void theOneStatementSitsWhereAwsPublishesItForTheSameDocument() {
        assertEquals(List.of(new PolicyStatementPositions.Span(3, 16, 7, 4)),
                PolicyStatementPositions.of(PUBLISHED_EXAMPLE));
    }

    @Test
    void eachStatementOfAListIsLocatedInTheOrderTheDocumentWritesThem() {
        String document = """
                {
                  "Version":"2012-10-17",
                  "Statement":[
                    {"Effect":"Allow","Action":"s3:GetObject","Resource":"*"},
                    {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}
                  ]
                }""";

        assertEquals(List.of(new PolicyStatementPositions.Span(3, 16, 4, 62),
                        new PolicyStatementPositions.Span(4, 62, 5, 61)),
                PolicyStatementPositions.of(document));
    }

    @Test
    void theStatementsOfAListSitWhereAwsRecordsThem() {
        String document = "{\"Version\": \"2012-10-17\", \"Statement\": [{\"Effect\": \"Allow\", "
                + "\"Action\": \"s3:GetObject\", \"Resource\": \"*\"}, {\"Effect\": \"Deny\", "
                + "\"Action\": \"s3:GetObject\", \"Resource\": \"*\", \"Condition\": {\"DateGreaterThan\": "
                + "{\"aws:CurrentTime\": \"2020-01-01T00:00:00Z\"}}}]}";

        assertEquals(List.of(new PolicyStatementPositions.Span(1, 41, 1, 103),
                        new PolicyStatementPositions.Span(1, 103, 1, 245)),
                PolicyStatementPositions.of(document));
    }

    /**
     * A one-line document, which is how a stored policy is usually held, puts both positions on
     * line 1, as AWS's same-account example does for the policy a user holds.
     */
    @Test
    void aDocumentOnOneLineIsLocatedOnThatLine() {
        String document = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"iam:GetUser\",\"Resource\":\"*\"}]}";

        // The bracket of the list sits in column 37 and the statement's close in column 93.
        assertEquals(List.of(new PolicyStatementPositions.Span(1, 38, 1, 94)),
                PolicyStatementPositions.of(document));
    }

    /**
     * A document the reader cannot get through carries no positions, which is what a document that
     * fails to parse contributes to a decision anyway.
     */
    @Test
    void aDocumentThatIsNoPolicyCarriesNoPositions() {
        assertEquals(List.of(), PolicyStatementPositions.of("{not-a-policy"));
        assertEquals(List.of(), PolicyStatementPositions.of("{\"Version\":\"2012-10-17\"}"));
        assertEquals(List.of(), PolicyStatementPositions.of("[]"));
        assertEquals(List.of(), PolicyStatementPositions.of(null));
        assertEquals(List.of(), PolicyStatementPositions.of("   "));
    }

    /**
     * A {@code Statement} list carrying something that is no statement still answers for it: the
     * parse keeps one entry per element, so an index into the statements is an index into these.
     */
    @Test
    void anElementThatIsNoStatementIsStillCounted() {
        assertEquals(3, PolicyStatementPositions.of(
                "{\"Statement\":[{\"Effect\":\"Allow\"},\"nonsense\",{\"Effect\":\"Deny\"}]}").size());
    }
}
