package io.floci.aws.services.cloudformation.provisioners;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What undoes a change of the tags of a KMS key, by the tags the key has when it is undone. */
class KmsTagChangeTest {

    @Test
    void theUndoTakesAwayAndGivesAgainOnlyTagsOfTheChange() {
        Set<String> changed = Set.of("stage", "added", "same", "dropped");
        Map<String, String> former = Map.of("stage", "old", "same", "1", "dropped", "1");
        List<String> calls = new ArrayList<>();

        KmsTagChange.back(changed, former, Map.of("stage", "new", "added", "1", "same", "1", "team", "blue"))
                .make(taken -> calls.add("untag " + new TreeSet<>(taken)),
                        given -> calls.add("tag " + new TreeMap<>(given)));
        assertEquals(List.of("untag [added, stage]", "tag {dropped=1, stage=old}"), calls);

        calls.clear();
        KmsTagChange.back(changed, former, Map.of("stage", "old", "same", "1", "dropped", "1", "team", "blue"))
                .make(taken -> calls.add("untag"), given -> calls.add("tag"));
        assertEquals(List.of(), calls, "the tags are back already");
    }
}
