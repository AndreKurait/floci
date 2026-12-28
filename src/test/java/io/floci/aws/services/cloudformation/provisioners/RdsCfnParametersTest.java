package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RdsCfnParametersTest {

    private static final Map<String, String> FORMER_TEMPLATE = Map.of("a", "1", "b", "2");

    /** The rules of AWS's UpdateHandler of each type, for a group whose values may have been changed by others. */
    @ParameterizedTest(name = "{0} holding {1}, template {2}")
    @CsvSource(delimiter = '|', nullValues = "none", value = {
            "DBParameterGroup        | a=1 b=2 | a=1 b=2 | a=1 b=2",
            "DBParameterGroup        | a=9 b=2 | a=1 b=2 | a=1 b=2",
            "DBParameterGroup        | a=9 b=9 | a=3     | a=3",
            "DBParameterGroup        | a=9 b=2 | none    | a=9 b=2",
            "DBParameterGroup        | a=9 c=3 | ''      | c=3",
            "DBClusterParameterGroup | a=1 b=2 | a=1 b=2 | a=1 b=2",
            "DBClusterParameterGroup | a=9 b=2 | a=1 b=2 | a=9 b=2",
            "DBClusterParameterGroup | a=9 b=2 | a=1     | a=1",
            "DBClusterParameterGroup | a=1 b=9 | a=3     | a=3 b=9",
            "DBClusterParameterGroup | a=9 b=2 | none    | a=9",
            "DBClusterParameterGroup | a=1 c=3 | ''      | c=3"})
    void anUpdateTakesWhatTheAwsHandlerWouldAndItsRecordNamesWhatItTouched(String kind, String holds, String template,
                                                                            String after) {
        Map<String, String> held = parameters(holds);
        StackResource r = new StackResource();
        r.setResourceType("AWS::RDS::" + kind);

        RdsCfnParameters.Change change =
                RdsCfnParameters.change(r.getResourceType(), held, FORMER_TEMPLATE, parameters(template));
        RdsCfnParameters.update(r, group(held), "g", "us-east-1", change);

        assertEquals(parameters(after), held);
        Map<String, String> before = parameters(holds);
        TreeSet<String> touched = new TreeSet<>(before.keySet());
        touched.addAll(held.keySet());
        touched.removeIf(name -> before.containsKey(name) && before.get(name).equals(held.get(name)));
        Map<String, String> restored = RdsCfnParameters.texts(
                CfnRollback.updateSnapshot(r, RdsCfnParameters.UNDO_ATTR).path("restore"));
        assertEquals(touched.stream().filter(before::containsKey).collect(Collectors.toMap(name -> name, before::get)),
                restored);
    }

    private static RdsCfnParameters.Group group(Map<String, String> held) {
        return new RdsCfnParameters.Group() {
            @Override
            public Map<String, String> parameters() {
                return Map.copyOf(held);
            }

            @Override
            public Map<String, String> applyMethods() {
                return Map.of();
            }

            @Override
            public void modify(Map<String, String> parameters, Map<String, String> applyMethods) {
                held.putAll(parameters);
            }

            @Override
            public void reset(List<String> names) {
                held.keySet().removeAll(names);
            }
        };
    }

    private static Map<String, String> parameters(String text) {
        return text == null ? null : Stream.of(text.split(" ")).filter(pair -> !pair.isBlank())
                .map(pair -> pair.split("="))
                .collect(Collectors.toMap(pair -> pair[0], pair -> pair[1], (first, second) -> second, TreeMap::new));
    }
}
