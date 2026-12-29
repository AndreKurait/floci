package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;

class StackSetTagReadTest {
    private static final String SET = "tag-snapshot";
    private StackSetService service;
    private Map<String, String> initialTags;

    @BeforeEach
    void setUp() {
        service = new StackSetService(mock(CloudFormationService.class), new InMemoryStorageFactory("000000000000"),
                AllowingAuthorizers.allowStackRoles());
        initialTags = new LinkedHashMap<>();
        initialTags.put("team", "red");
        initialTags.put("owner", "original");
        service.createStackSet(SET, "{\"Resources\":{}}", null, null, initialTags, null);
    }

    /** The tags IAM gives a resource-tag condition: the stack set's, read on its ARN in the account it names. */
    @Test
    void storedTagsReadsTheStackSetItsArnNames() {
        String arn = service.stackSetArn(SET, "us-east-1").orElseThrow();

        assertEquals(initialTags, service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(":000000000000:", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(arn.substring(0, arn.lastIndexOf(':')) + ":not-its-id"));
        assertEquals(Map.of(), service.storedTags(arn.replace("stackset/", "stack/")));
    }

    @Test
    void updatingTagsLeavesAnActiveReadOnItsOriginalMap() {
        Map<String, String> tagsBeingRead = service.describeStackSet(SET).getTags();
        Iterator<Map.Entry<String, String>> iterator = tagsBeingRead.entrySet().iterator();
        assertEquals("team", iterator.next().getKey());
        Map<String, String> updated = Map.of("team", "blue", "owner", "updated");

        service.updateStackSet(SET, null, null, null, updated, null);

        Map.Entry<String, String> remaining = assertDoesNotThrow(iterator::next);
        assertEquals("owner", remaining.getKey());
        assertEquals("original", remaining.getValue());
        assertEquals(initialTags, tagsBeingRead);
        assertEquals(updated, service.describeStackSet(SET).getTags());
    }

    @Test
    void updatingTagsCopiesTheRequestMap() {
        Map<String, String> updated = new LinkedHashMap<>();
        updated.put("team", "blue");
        service.updateStackSet(SET, null, null, null, updated, null);

        updated.put("team", "green");

        assertEquals(Map.of("team", "blue"), service.describeStackSet(SET).getTags());
    }


    @Test
    void anUpdateSaysWhichTagsItTakesAwayBeforeItDoes() {
        Map<String, String> held = new LinkedHashMap<>(initialTags);
        held.put("aws:cloudformation:stack-name", "one");
        service.createStackSet("owned", "{\"Resources\":{}}", null, null, held, null);

        assertThrows(IllegalStateException.class, () -> update(Map.of("team", "blue"), keys -> {
            assertEquals(Set.of("owner"), keys);
            throw new IllegalStateException();
        }));
        assertEquals(held, service.describeStackSet("owned").getTags());

        update(null, keys -> fail("Tags left out of the request stay: " + keys));
        assertEquals(held, service.describeStackSet("owned").getTags());

        update(Map.of(), keys -> assertEquals(Set.of("team", "owner"), keys));
        assertEquals(Map.of("aws:cloudformation:stack-name", "one"), service.describeStackSet("owned").getTags());
    }

    private void update(Map<String, String> tags, Consumer<Set<String>> untagged) {
        service.updateStackSet("owned", null, null, null, tags, null, null, null, null, null, null, null, null,
                untagged);
    }
}
