package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MovedTagsTest {

    private static final String TYPE = "AWS::ECS::TaskDefinition";
    private static final String ARN = "arn:aws:ecs:us-east-1:000000000000:task-definition/web:1";
    private static final String OTHER_ARN = "arn:aws:ecs:us-east-1:000000000000:task-definition/web:2";
    private static final JsonNode BEFORE = props("\"kept\": \"1\", \"changed\": \"old\", \"dropped\": \"x\"");
    private static final JsonNode AFTER = props("\"kept\": \"1\", \"changed\": \"new\", \"added\": \"y\"");
    private static final Map<String, String> FOUND = Map.of("kept", "1", "changed", "old", "dropped", "x", "outside",
            "z", "aws:cloudformation:stack-name", "my-stack");

    private final Map<String, String> held = new TreeMap<>(FOUND);
    private final List<String> calls = new ArrayList<>();
    private StackResource resource;

    @BeforeEach
    void makeTheResource() {
        resource = ProvisionContexts.resource(TYPE, "Web");
        resource.setPhysicalId(ARN);
    }

    @Test
    void anUpdateMovesTheTagsOfTheTemplatesAndLeavesTheOthers() {
        MovedTags.move(resource, AFTER, changing(BEFORE, AFTER), ARN, this::tagging);

        assertEquals(List.of("untag [dropped]", "tag {added=y, changed=new}"), calls);
        assertEquals(Map.of("kept", "1", "changed", "new", "added", "y", "outside", "z",
                "aws:cloudformation:stack-name", "my-stack"), held);
    }

    @Test
    void itsRollbackPutsBackWhatItFoundOnce() {
        MovedTags.move(resource, AFTER, changing(BEFORE, AFTER), ARN, this::tagging);
        held.put("late", "given after the update");

        assertTrue(MovedTags.restore(resource, this::tagging));

        Map<String, String> expected = new TreeMap<>(FOUND);
        expected.put("late", "given after the update");
        assertEquals(expected, held);
        assertEquals(Map.of(), resource.getAttributes());
        assertFalse(MovedTags.restore(resource, this::tagging));
    }

    @Test
    void anUpdateWithoutTagsTakesAwayThoseOfTheStack() {
        JsonNode none = ProvisionContexts.json("{}");

        MovedTags.move(resource, none, changing(BEFORE, none), ARN, this::tagging);

        assertEquals(List.of("untag [kept, changed, dropped]"), calls);
        assertEquals(Map.of("outside", "z", "aws:cloudformation:stack-name", "my-stack"), held);
    }

    @Test
    void anUpdateThatLeavesTheTagsAsksForNothing() {
        held.remove("dropped");

        MovedTags.move(resource, BEFORE, changing(BEFORE, BEFORE), ARN, this::tagging);

        assertEquals(List.of(), calls);
        assertEquals(Map.of(), resource.getAttributes());
    }

    /** The rollback asks whether the update of the tags is undone, and there is nothing to undo. */
    @Test
    void anUpdateToTheTagsTheResourceHasAlreadyIsUndoneToo() {
        held.remove("dropped");
        held.putAll(Map.of("changed", "new", "added", "y"));
        Map<String, String> found = Map.copyOf(held);

        MovedTags.move(resource, AFTER, changing(BEFORE, AFTER), ARN, this::tagging);

        assertTrue(MovedTags.restore(resource, this::tagging));
        assertEquals(List.of(), calls);
        assertEquals(found, held);
    }

    @Test
    void whatWasTakenAwayComesBackWhereGivingFails() {
        IllegalStateException failure = new IllegalStateException("no");

        assertEquals(failure, assertThrows(IllegalStateException.class, () -> MovedTags.move(resource, AFTER,
                changing(BEFORE, AFTER), ARN, (arn, region) -> new MovedTags.Calls(() -> held, this::untag, tags -> {
                    if (tags.containsKey("added")) {
                        throw failure;
                    }
                    held.putAll(tags);
                }))));

        assertEquals(FOUND, held);
        assertFalse(MovedTags.restore(resource, this::tagging));
    }

    /** The retry of an update whose rollback failed has no previous template to tell the stack's tags from others. */
    /** With a record of its tags alone, the resource would pass for undone and keep the settings of the update. */
    @Test
    void anUpdateForGoodLeavesNoRecordAlsoWhereItsTagsCannotBePutBack() {
        MovedTags.Calls refused = new MovedTags.Calls(() -> Map.copyOf(held), this::untag, tags -> {
            throw new IllegalStateException("refused");
        });

        assertThrows(IllegalStateException.class, () -> MovedTags.moveForGood(resource, Map.of("added", "y"),
                changing(BEFORE, AFTER), ARN, (arn, region) -> refused));
        assertTrue(resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertFalse(MovedTags.restore(resource, this::tagging));

        held.putAll(FOUND);
        assertThrows(IllegalStateException.class, () -> MovedTags.moveAllForGood(resource, Map.of("added", "y"),
                changing(BEFORE, AFTER), ARN, (arn, region) -> refused));
        assertFalse(MovedTags.restore(resource, this::tagging));
    }

    @Test
    void anUpdateWithoutAPreviousTemplateTakesAwayWhatTheLastOneGave() {
        MovedTags.move(resource, AFTER, changing(BEFORE, AFTER), ARN, this::tagging);
        JsonNode none = ProvisionContexts.json("{}");

        MovedTags.move(resource, none, ProvisionContexts.standalone(ARN, null), ARN, this::tagging);

        assertEquals(Map.of("outside", "z", "aws:cloudformation:stack-name", "my-stack"), held);
    }

    @Test
    void movingAllTakesAwayEveryTagButThoseOfAws() {
        MovedTags.moveAll(resource, AFTER, changing(BEFORE, AFTER), ARN, this::tagging);

        assertEquals(Map.of("kept", "1", "changed", "new", "added", "y", "aws:cloudformation:stack-name", "my-stack"),
                held);
        assertTrue(MovedTags.restore(resource, this::tagging));
        assertEquals(FOUND, held);
    }

    /** The other one got its tags when it was made, so what the stack gave the first one says nothing about it. */
    @ParameterizedTest
    @ValueSource(strings = {ARN, OTHER_ARN})
    void aTagOfAResourceMadeAnewGoesWithTheTemplate(String madeAnew) {
        StackResource first = ProvisionContexts.provisionUpdate(new Tagging(null), resource, AFTER,
                changing(BEFORE, AFTER));
        assertEquals(Map.of("kept", "1", "changed", "new", "added", "y", "outside", "z",
                "aws:cloudformation:stack-name", "my-stack"), held);

        JsonNode other = props("\"kept\": \"1\", \"later\": \"2\"");
        StackResource second = ProvisionContexts.provisionUpdate(new Tagging(madeAnew), first, other,
                changing(AFTER, other));
        assertEquals(Map.of("kept", "1", "later", "2"), held);
        held.put("added", "by hand");

        JsonNode last = props("\"kept\": \"1\"");
        ProvisionContexts.provisionUpdate(new Tagging(null), second, last,
                ProvisionContexts.changing(TYPE, madeAnew, other, last));
        assertEquals(Map.of("kept", "1", "added", "by hand"), held);
    }

    /** The resource before is the one again, and the record is that of its tags. */
    @Test
    void aRolledBackReplacementLeavesTheKeysOfTheResourceBefore() {
        StackResource first = ProvisionContexts.provisionUpdate(new Tagging(null), resource, AFTER,
                changing(BEFORE, AFTER));
        Map<String, String> tags = Map.copyOf(held);
        JsonNode other = props("\"later\": \"2\"");
        StackResource second = ProvisionContexts.provisionUpdate(new Tagging(OTHER_ARN), first, other,
                changing(AFTER, other));

        assertTrue(ReplacementCleanup.rollback(second, (type, id, region) -> assertEquals(OTHER_ARN, id)));
        held.clear();
        held.putAll(tags);
        MovedTags.move(second, ProvisionContexts.json("{}"), ProvisionContexts.standalone(ARN, null), ARN,
                this::tagging);

        assertEquals(Map.of("outside", "z", "aws:cloudformation:stack-name", "my-stack"), held);
    }

    /** As the provisioners do: tags are part of making a resource, and are moved where there is one. */
    private final class Tagging implements CfnResourceProvisioner {

        private final String madeAnew;

        private Tagging(String madeAnew) {
            this.madeAnew = madeAnew;
        }

        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
            if (madeAnew == null) {
                MovedTags.move(r, props, ctx, r.getPhysicalId(), (arn, region) -> tagging(ARN, region));
                return;
            }
            r.setPhysicalId(madeAnew);
            held.clear();
            held.putAll(ctx.resolveTags(props, "Tags"));
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            throw new UnsupportedOperationException();
        }
    }

    private MovedTags.Calls tagging(String arn, String region) {
        assertEquals(ARN + " us-east-1", arn + " " + region);
        Consumer<Map<String, String>> tag = tags -> {
            calls.add("tag " + new TreeMap<>(tags));
            held.putAll(tags);
        };
        return new MovedTags.Calls(() -> Map.copyOf(held), this::untag, tag);
    }

    private void untag(List<String> keys) {
        calls.add("untag " + keys);
        keys.forEach(held::remove);
    }

    private static ProvisionContext changing(JsonNode before, JsonNode after) {
        return ProvisionContexts.changing(TYPE, ARN, before, after);
    }

    private static JsonNode props(String tags) {
        return ProvisionContexts.json("{\"Tags\": {" + tags + "}}");
    }
}
