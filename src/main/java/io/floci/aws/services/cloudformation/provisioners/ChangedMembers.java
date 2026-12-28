package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * What an update changed of what the records say from which it is undone. That goes back, with the other settings of
 * the same requests ({@link UndoneTogether}). Whoever rolls the update back is asked for the right to those requests
 * alone, so the rest stays as it is by then, also where somebody changed it since.
 */
final class ChangedMembers {

    /** The changed members by the attribute that has the record, a JSON object, until the update is undone or done. */
    static final String CHANGED_ATTR = "__FlociHandlerChanged";

    private static final Logger LOG = Logger.getLogger(ChangedMembers.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private ChangedMembers() {
    }

    /**
     * The answer of {@link CfnResourceProvisioner#undoRecordsNow} for a record under {@code attribute}: none where the
     * resource has no such record, or where {@code read} gives null.
     *
     * @param read gives a copy of the record what the resource has now
     */
    static Map<String, JsonNode> now(StackResource resource, String attribute, Function<ObjectNode, JsonNode> read) {
        if (!(CfnRollback.updateSnapshot(resource, attribute) instanceof ObjectNode record)) {
            return Map.of();
        }
        JsonNode now = read.apply(record);
        return now == null ? Map.of() : Map.of(attribute, now);
    }

    /**
     * Notes what the provision that ends now changed. A record that it left as it was {@code found} is the one of an
     * earlier update, and is put back whole.
     */
    static void note(StackResource resource, CfnResourceProvisioner owner, Map<String, String> found) {
        if (CfnHandlerWork.addedNothing(resource, found)) {
            return;
        }
        ObjectNode notes = MAPPER.createObjectNode();
        read(resource, owner).forEach((attribute, now) -> {
            String record = resource.getAttributes().get(attribute);
            if (record != null && record != found.get(attribute)) {
                notes.set(attribute, MAPPER.valueToTree(between(MAPPER.readTree(record), now)));
            }
            HeldPasswords.releaseAll(now, MAPPER.createObjectNode());
        });
        if (!notes.isEmpty()) {
            resource.getAttributes().put(CHANGED_ATTR, notes.toString());
        }
    }

    /**
     * Has the undo that comes next put back only what the update changed, with what the same requests write: the
     * records say of the rest what the resource has now. One without a note, as an older image left it, stays as it is.
     */
    static void leaveTheRest(StackResource resource, CfnResourceProvisioner owner) {
        JsonNode notes = CfnRollback.updateSnapshot(resource, CHANGED_ATTR);
        if (notes == null) {
            return;
        }
        UndoneTogether requests = new UndoneTogether(resource.getResourceType());
        read(resource, owner).forEach((attribute, now) -> {
            JsonNode kept = MAPPER.createObjectNode();
            if (notes.has(attribute) && resource.getAttributes().containsKey(attribute)) {
                JsonNode before = CfnRollback.updateSnapshot(resource, attribute);
                kept = undone(requests.with(paths(notes.path(attribute)), before, now), before, now);
                HeldPasswords.releaseAll(before, kept);
                resource.getAttributes().put(attribute, kept.toString());
            }
            HeldPasswords.releaseAll(now, kept);
        });
    }

    /** What the records say now, or nothing where that can't be told, as the resource is gone. */
    private static Map<String, JsonNode> read(StackResource resource, CfnResourceProvisioner owner) {
        try {
            return owner.undoRecordsNow(resource);
        } catch (RuntimeException gone) {
            LOG.debugv("What {0} has now is not known: {1}", resource.getLogicalId(), gone.getMessage());
            return Map.of();
        }
    }

    /** The paths of the members that differ, each a list of names. */
    static List<List<String>> between(JsonNode before, JsonNode after) {
        List<List<String>> paths = new ArrayList<>();
        // Read again, as before was: a number is another node before it is written than after.
        compare(before, MAPPER.readTree(after.toString()), List.of(), paths);
        return paths;
    }

    private static void compare(JsonNode before, JsonNode after, List<String> path, List<List<String>> paths) {
        if (before.isObject() && after.isObject() && !HeldPasswords.isRecord(before)) {
            Set<String> names = new TreeSet<>(before.propertyNames());
            names.addAll(after.propertyNames());
            names.forEach(name -> compare(before.path(name), after.path(name), member(path, name), paths));
        } else if (!HeldPasswords.same(before, after)) {
            paths.add(path);
        }
    }

    static List<String> member(List<String> path, String name) {
        List<String> member = new ArrayList<>(path);
        member.add(name);
        return member;
    }

    /** What the resource has {@code now}, with the members under {@code paths} as they were {@code before}. */
    private static JsonNode undone(Iterable<List<String>> paths, JsonNode before, JsonNode now) {
        if (!before.isObject() || !now.isObject()) {
            return before;
        }
        ObjectNode undone = (ObjectNode) now.deepCopy();
        keepPasswords(undone, before);
        for (List<String> path : paths) {
            if (path.isEmpty()) {
                return before;
            }
            putBack(undone, before, path);
        }
        return undone;
    }

    private static List<List<String>> paths(JsonNode noted) {
        return noted.valueStream().map(path -> path.valueStream().map(JsonNode::stringValue).toList()).toList();
    }

    /** The passwords that are the same stay the ones held for the update. */
    private static void keepPasswords(ObjectNode undone, JsonNode before) {
        for (String name : List.copyOf(undone.propertyNames())) {
            JsonNode member = undone.path(name);
            JsonNode former = before.path(name);
            if (HeldPasswords.isRecord(member) && HeldPasswords.same(former, member)) {
                undone.set(name, former);
            } else if (member instanceof ObjectNode structure) {
                keepPasswords(structure, former);
            }
        }
    }

    private static void putBack(ObjectNode undone, JsonNode before, List<String> path) {
        String name = path.getFirst();
        JsonNode former = before.path(name);
        if (path.size() > 1 && former.isObject() && undone.path(name) instanceof ObjectNode member) {
            putBack(member, former, path.subList(1, path.size()));
        } else if (former.isMissingNode()) {
            undone.remove(name);
        } else {
            undone.set(name, former);
        }
    }
}
