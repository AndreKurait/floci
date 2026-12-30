package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.CsvClassifier;
import software.amazon.awssdk.services.glue.model.GrokClassifier;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack with an {@code AWS::Glue::Classifier} of two kinds, read back through Glue. */
@QuarkusTest
class GlueClassifierCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-glue-classifier", TestAccounts.randomId());

    @Test
    void theClassifiersAreMadeChangedReplacedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", "events", ""));
        String table = output(created, "Table");
        assertTrue(table.startsWith(stack.name() + "-Csv-"), table);
        assertEquals(table, output(created, "TableName"));
        assertEquals("events", output(created, "Lines"));
        assertEquals("events", output(created, "LinesName"));
        assertHeld("old", table, "events");

        stack.update(template("new", "events", CfnStackWaits.failingResourceAfter("Grok")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHeld("old", table, "events");

        Stack updated = stack.update(template("new", "events", ""), "UPDATE_COMPLETE");
        assertEquals(table, output(updated, "Table"));
        assertHeld("new", table, "events");

        Stack replaced = stack.update(template("new", "lines", ""), "UPDATE_COMPLETE");
        assertEquals("lines", output(replaced, "Lines"));
        assertEquals("lines", output(replaced, "LinesName"));
        assertHeld("new", table, "lines");

        stack.delete();
        assertEquals(List.of(), glue().getClassifiers(request -> { }).classifiers());
    }

    private void assertHeld(String stage, String table, String lines) {
        boolean changed = "new".equals(stage);
        assertEquals(2, glue().getClassifiers(request -> { }).classifiers().size());
        CsvClassifier csv = glue().getClassifier(request -> request.name(table)).classifier().csvClassifier();
        assertEquals(changed ? "|" : ",", csv.delimiter());
        assertEquals(changed ? List.of() : List.of("id", "amount"), csv.header());
        assertEquals(changed ? List.of("INT", "STRING") : List.of(), csv.customDatatypes());
        GrokClassifier grok = glue().getClassifier(request -> request.name(lines)).classifier().grokClassifier();
        assertEquals(stage, grok.classification());
        assertEquals("%{WORD:level} %{GREEDYDATA:msg}", grok.grokPattern());
    }

    private GlueClient glue() {
        return stack.client(GlueClient.builder());
    }

    private static String template(String stage, String lines, String more) {
        boolean changed = "new".equals(stage);
        return """
                {"Resources": {
                  "Csv": {"Type": "AWS::Glue::Classifier", "Properties": {"CsvClassifier": {
                    "Delimiter": "%4$s", %5$s}}},
                  "Grok": {"Type": "AWS::Glue::Classifier", "Properties": {"GrokClassifier": {"Name": "%2$s",
                    "Classification": "%1$s", "GrokPattern": "%%{WORD:level} %%{GREEDYDATA:msg}"}}}%3$s},
                 "Outputs": {
                  "Table": {"Value": {"Ref": "Csv"}}, "TableName": {"Value": {"Fn::GetAtt": ["Csv", "Name"]}},
                  "Lines": {"Value": {"Ref": "Grok"}}, "LinesName": {"Value": {"Fn::GetAtt": ["Grok", "Name"]}}}}
                """.formatted(stage, lines, more, changed ? "|" : ",",
                changed ? "\"ContainsCustomDatatype\": [\"INT\", \"STRING\"]" : "\"Header\": [\"id\", \"amount\"]");
    }
}
