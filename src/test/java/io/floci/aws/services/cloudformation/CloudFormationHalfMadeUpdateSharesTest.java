package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationHalfMadeUpdateFixture.Look;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The classes of {@link CloudFormationHalfMadeUpdateFixture} have each case once for each {@link Look}. */
class CloudFormationHalfMadeUpdateSharesTest {

    private static final Path CLASSES = Path.of("src/test/java/io/floci/aws/services/cloudformation");
    private static final Path RESOURCES = Path.of("src/test/resources/cloudformation");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void eachCaseIsInExactlyOnePartOfOneClass() throws Exception {
        List<CloudFormationHalfMadeUpdateFixture> classes = classes();
        for (Look look : Look.values()) {
            Map<String, Integer> once = new TreeMap<>();
            count(once, "update-audit/cases.json", Set.of());
            count(once, "update-tags/cases.json", leftOut());
            if (look == Look.AFTER_A_CONTINUED_ROLLBACK) {
                count(once, "update-audit/replayed-cases.json", Set.of());
            }
            assertEquals(List.of(), once.entrySet().stream().filter(one -> one.getValue() > 1).toList(),
                    "Two cases of the same name, of which only one would run");

            Map<String, JsonNode> cases = CloudFormationHalfMadeUpdateFixture.cases(look, Map.of());
            Map<String, Integer> run = new TreeMap<>();
            for (CloudFormationHalfMadeUpdateFixture one : classes) {
                if (one.look == look) {
                    CloudFormationHalfMadeUpdateFixture.parts().forEach(part ->
                            one.casesOfPart(cases, part).keySet().forEach(name -> run.merge(name, 1, Integer::sum)));
                }
            }
            assertEquals(once, run, "Each case belongs to one part of one class that looks " + look);
        }
    }

    /** The cases of the tag updates whose type the audit has one of, or for whose tags the resource is replaced. */
    private static Set<String> leftOut() throws IOException {
        Set<String> audited = new TreeSet<>();
        read("update-audit/cases.json").forEach(one -> audited.add(one.get("type").asString()));
        Set<String> leftOut = new TreeSet<>();
        read("update-tags/cases.json").properties().forEach(named -> {
            String type = named.getValue().get("type").asString();
            if (audited.contains(type)
                    || !named.getValue().has("b") && CloudFormationTagUpdateTest.tagsReplace(type)) {
                leftOut.add(named.getKey());
            }
        });
        return leftOut;
    }

    private static void count(Map<String, Integer> names, String file, Set<String> leftOut) throws IOException {
        read(file).properties().stream().map(Map.Entry::getKey).filter(name -> !leftOut.contains(name))
                .forEach(name -> names.merge(name, 1, Integer::sum));
    }

    private static JsonNode read(String file) throws IOException {
        return MAPPER.readTree(Files.readString(RESOURCES.resolve(file)));
    }

    private static List<CloudFormationHalfMadeUpdateFixture> classes() throws IOException,
            ReflectiveOperationException {
        List<String> names;
        try (Stream<Path> files = Files.list(CLASSES)) {
            names = files.map(file -> file.getFileName().toString())
                    .filter(name -> name.startsWith("CloudFormationHalfMade") && name.endsWith("Test.java"))
                    .map(name -> name.substring(0, name.length() - ".java".length())).sorted().toList();
        }
        List<CloudFormationHalfMadeUpdateFixture> classes = new ArrayList<>();
        for (String name : names) {
            Class<?> type = Class.forName(CloudFormationHalfMadeUpdateFixture.class.getPackageName() + "." + name);
            if (CloudFormationHalfMadeUpdateFixture.class.isAssignableFrom(type)) {
                classes.add((CloudFormationHalfMadeUpdateFixture) type.getDeclaredConstructor().newInstance());
            }
        }
        return classes;
    }
}
