package io.floci.aws.core.common;

import jakarta.enterprise.inject.Instance;

import java.util.List;

/**
 * The {@link StoredResourceArns} finders by the namespace they serve. A request asks for them several times, so the
 * beans are looked up once ({@link BeansOnce}). Which namespace each serves is asked every time: a test can put a mock,
 * which serves none, in a finder's place for a while, and what one test sees must not depend on who asked first.
 */
public final class StoredResourceArnsByNamespace {

    private final Instance<StoredResourceArns> finders;

    /** {@code finders} may be null, which serves nothing. */
    public StoredResourceArnsByNamespace(Instance<StoredResourceArns> finders) {
        this.finders = BeansOnce.of(finders);
    }

    /** The finders of {@code namespace} in their own order; none for null and for a namespace that nobody serves. */
    public List<StoredResourceArns> of(String namespace) {
        if (finders == null || namespace == null || finders.isUnsatisfied()) {
            return List.of();
        }
        return finders.stream().filter(finder -> namespace.equals(finder.namespace())).toList();
    }
}
