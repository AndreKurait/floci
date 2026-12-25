package io.floci.aws.core.common;

import jakarta.enterprise.inject.Instance;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@link StoredResourceArns} finders by the namespace they serve. A request asks for them several times, and a walk
 * through an {@link Instance} looks up every one of its beans anew. They are fixed once the application is built, so one
 * walk is enough. It is made when somebody first asks, and not before, because a finder's service can need whoever holds
 * this.
 */
public final class StoredResourceArnsByNamespace {

    private final Instance<StoredResourceArns> finders;
    private volatile Map<String, List<StoredResourceArns>> byNamespace;

    /** {@code finders} may be null, which serves nothing. */
    public StoredResourceArnsByNamespace(Instance<StoredResourceArns> finders) {
        this.finders = finders;
    }

    /** The finders of {@code namespace} in their own order; none for null and for a namespace that nobody serves. */
    public List<StoredResourceArns> of(String namespace) {
        if (finders == null || namespace == null) {
            return List.of();
        }
        Map<String, List<StoredResourceArns>> found = byNamespace;
        if (found == null) {
            found = read(finders);
            byNamespace = found;
        }
        return found.getOrDefault(namespace, List.of());
    }

    private static Map<String, List<StoredResourceArns>> read(Instance<StoredResourceArns> finders) {
        if (finders.isUnsatisfied()) {
            return Map.of();
        }
        Map<String, List<StoredResourceArns>> found = new HashMap<>();
        for (StoredResourceArns finder : finders) {
            if (finder.namespace() != null) {
                found.computeIfAbsent(finder.namespace(), namespace -> new ArrayList<>()).add(finder);
            }
        }
        found.replaceAll((namespace, served) -> List.copyOf(served));
        return Map.copyOf(found);
    }
}
