package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.InlineMocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class CfnRollbackTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * A stored tag snapshot reads back the keys sorted and the values as the resource held them:
     * a key it did not carry has no value, and a null value stays null rather than the text "null".
     */
    @Test
    void aStoredTagSnapshotReadsBackTheTagsAsTheyWere() throws Exception {
        Map<String, String> current = new HashMap<>();
        current.put("kept", "value");
        current.put("unset", null);
        ObjectNode snapshot = MAPPER.createObjectNode();

        CfnRollback.putTagSnapshot(snapshot, List.of("unset", "kept", "absent"), current);

        ObjectNode stored = (ObjectNode) MAPPER.readTree(snapshot.toString());
        assertEquals(List.of("absent", "kept", "unset"), CfnRollback.snapshotTagKeys(stored));
        assertEquals(current, CfnRollback.snapshotTags(stored));
    }

    /** What has gone is not the stack's to delete any more, and another one may have its name. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyWhatIsStillThereIsLeftToTheRollback(boolean gone) {
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        when(work.removalRefusal(any(), any(), any(), any())).thenReturn(Optional.of("not authorized to delete"));
        ProvisionContext ctx = ProvisionContexts.asking(work, ProvisionContexts.standalone(null, null));
        StackResource made = new StackResource();
        made.setPhysicalId("data");
        RuntimeException failure = new IllegalStateException("refused");

        assertSame(failure, assertThrows(IllegalStateException.class, () -> CfnRollback.guardedCreate(made, ctx,
                () -> gone, () -> { }, () -> {
                    throw failure;
                })));

        assertEquals(gone ? null : "true", made.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertEquals(gone ? "true" : null, made.getAttributes().get(CfnRollback.ROLLBACK_DELETED_ATTR));
    }
}
