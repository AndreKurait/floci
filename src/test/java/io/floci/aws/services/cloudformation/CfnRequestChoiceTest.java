package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.common.JacksonConfig.jsonMapper;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where the requests of several actions may write a property, the engine is content with the right to any of them, so
 * the provisioner has to ask for the one it makes. Each such action has a case of
 * {@link CloudFormationRequestChoiceIamIntegrationTest} that needs it, or a reason in {@code request-choices.tsv}.
 */
class CfnRequestChoiceTest {

    private static final Path LISTED = Path.of("src/test/resources/cloudformation/request-choices.tsv");
    private static final Path TESTS = Path.of("src/test/java/io/floci/aws/services/cloudformation");

    @Test
    void eachActionThatMayWriteAPropertyBesideOthersIsShownToBeNeeded() throws IOException {
        Set<String> choices = VendoredResources.read(CfnHandlerRequests.RESOURCE_NAME, "requests",
                        in -> jsonMapper().readTree(in).path("types")).properties().stream()
                .flatMap(type -> choices(type.getKey(), type.getValue()))
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> shown = CloudFormationRequestChoiceIamIntegrationTest.CASES.lines()
                .map(line -> line.strip().split(" *\\| *"))
                .flatMap(fields -> rows(fields[0], fields[1], fields[5] + " " + fields[6]))
                .collect(Collectors.toSet());
        choices.removeAll(shown);

        assertEquals(choices, listed().stream().flatMap(line -> rows(line[0], line[1], line[2]))
                .collect(Collectors.toCollection(TreeSet::new)), "give each a case, or its reason in " + LISTED);
    }

    @Test
    void aReasonIsOneOfThreeAndATestNamesTheActions() throws IOException {
        for (String[] line : listed()) {
            String[] reason = line[3].split(": ", 2);
            assertTrue(Set.of("either", "not made", "tested").contains(reason[0]) && !reason[1].isBlank(), line[3]);
            if ("tested".equals(reason[0])) {
                String test = Files.readString(TESTS.resolve(reason[1] + ".java"));
                for (String action : line[2].split(" ")) {
                    assertTrue(test.contains(action.substring(action.indexOf(':') + 1)), action + " in " + reason[1]);
                }
            }
        }
    }

    private static List<String[]> listed() throws IOException {
        return Files.readAllLines(LISTED).stream().filter(line -> !line.startsWith("#"))
                .map(line -> line.split("\t")).toList();
    }

    /** What an update may do by several actions, but for a property that only another resource can have changed. */
    private static Stream<String> choices(String type, JsonNode entry) {
        Stream<String> written = entry.path("writes").valueStream().flatMap(JsonNode::valueStream)
                .map(JsonNode::stringValue).distinct();
        return Stream.concat(
                        written.map(property -> Map.entry(property,
                                List.of(CfnHandlerRequests.writing(type, property, Grant.GIVE)))),
                        CfnHandlerRequests.granting(type).stream().map(property -> Map.entry(property,
                                List.of(CfnHandlerRequests.needs(type, property, Grant.GIVE),
                                        CfnHandlerRequests.needs(type, property, Grant.TAKE)))))
                .filter(each -> CfnCreateOnlyProperties.getCreateOnlyProperties(type).stream()
                        .noneMatch(createOnly -> CfnCreateOnlyProperties.isUnder(each.getKey(), createOnly)))
                .flatMap(each -> each.getValue().stream()
                        .map(needs -> needs.stream().map(Need::action).collect(Collectors.toSet()))
                        .filter(actions -> actions.size() > 1)
                        .flatMap(actions -> rows(type, each.getKey(), String.join(" ", actions))));
    }

    private static Stream<String> rows(String type, String property, String actions) {
        return Stream.of(actions.split(" ")).map(action -> type + " " + property + " " + action);
    }
}
