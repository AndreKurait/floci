package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MovedTagsTest {

    private static final String TYPE = "AWS::ECS::TaskDefinition";
    private static final String ARN = "arn:aws:ecs:us-east-1:000000000000:task-definition/web:1";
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
