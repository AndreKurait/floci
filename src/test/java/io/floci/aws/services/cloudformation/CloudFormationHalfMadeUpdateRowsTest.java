package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.CloudFormationHalfMadeUpdateFixture.Left;
import io.floci.aws.services.cloudformation.CloudFormationHalfMadeUpdateFixture.Look;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;
import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the rows of {@link CloudFormationHalfMadeUpdateFixture} are for, and when they are no longer. */
class CloudFormationHalfMadeUpdateRowsTest {

    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation/update-audit");
    private static final String ALIAS = "AWS::Lambda::Alias";
    private static final Left EMPTY = new Left(ALIAS, "lambda-aliases.description",
            "Aliasab CloudWatchLogsService.createLogGroup#1 > lambda-aliases.description =");
    private static final Left OPEN = new Left(ALIAS, "lambda-aliases.description", "an empty text for none");

    @Test
    void anOpenLinePassesOnlyWhileWhatItNamesIsThere() {
        check(List.of(EMPTY), Set.of(ALIAS), List.of(OPEN));

        String unknown = assertThrows(AssertionFailedError.class,
                () -> check(List.of(EMPTY), Set.of(ALIAS), List.of())).getMessage();
        assertTrue(unknown.contains("left something changed"), unknown);
        String repaired = assertThrows(AssertionFailedError.class,
                () -> check(List.of(), Set.of(ALIAS), List.of(OPEN))).getMessage();
        assertTrue(repaired.contains("These are repaired, so \"rollback\" goes from their lines"), repaired);
        // Another part of the class has the type.
        check(List.of(), Set.of(), List.of(OPEN));
    }

    @Test
    void aRowForOneMoreRecordCanNameAValueOfIt() {
        Left revision = new Left("AWS::Batch::JobDefinition", "batch-job-definitions", "BatchJobDefinitionab call#1"
                + " >> one more record: [batch-job-definitions.revision = 2, batch-job-definitions.status = ACTIVE]");

        assertTrue(row("batch-job-definitions >>").covers(revision));
        assertTrue(row("batch-job-definitions >> status = ACTIVE").covers(revision));
        assertTrue(row("batch-job-definitions >> revision = 2").covers(revision));
        assertFalse(row("batch-job-definitions >> status = INACTIVE").covers(revision));
        assertFalse(row("batch-job-definitions >> status = ACT").covers(revision));
        assertFalse(row("batch-jobs >> status = ACTIVE").covers(revision));
        assertFalse(row("batch-job-definitions.").covers(revision));
    }

    @Test
    void eachOpenLineIsForACaseOfItsLooks() throws Exception {
        for (Map.Entry<Look, List<Left>> open : CloudFormationHalfMadeUpdateFixture.open().entrySet()) {
            Set<String> types = CloudFormationHalfMadeUpdateFixture.cases(open.getKey(), Map.of()).values().stream()
                    .map((JsonNode one) -> one.get("type").asString()).collect(Collectors.toSet());
            assertEquals(List.of(), open.getValue().stream().filter(one -> !types.contains(one.type())).toList());
        }
        Set<List<String>> fields = new HashSet<>();
        for (String file : List.of("open-half-made-updates.tsv", "half-made-updates.tsv")) {
            for (String line : Files.readAllLines(RESOURCES.resolve(file))) {
                assertTrue(fields.add(List.of(line.split("\t")).subList(0, 2)), "Another line has this field: " + line);
            }
        }
    }

    private static Left row(String field) {
        return new Left("AWS::Batch::JobDefinition", field, "a reason");
    }

    private static void check(List<Left> found, Set<String> own, List<Left> open) {
        CloudFormationHalfMadeUpdateFixture.check(Look.AFTER_ITS_ROLLBACK, found, own, Set.of(ALIAS), List.of(),
                List.of(), open);
    }
}
