package io.floci.aws.core.common;

import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The finders of stored ARNs by namespace, whose beans are looked up once. */
@SuppressWarnings("unchecked")
class StoredResourceArnsByNamespaceTest {

    private final Instance<StoredResourceArns> beans = mock(Instance.class);

    @Test
    void eachNamespaceHasItsFindersInTheirOrderFromOneWalk() {
        StoredResourceArns bucket = finder("s3");
        StoredResourceArns key = finder("kms");
        StoredResourceArns accessPoint = finder("s3");
        StoredResourceArns ofNobody = finder(null);
        when(beans.iterator()).thenReturn(List.of(bucket, key, accessPoint, ofNobody).iterator());
        StoredResourceArnsByNamespace finders = new StoredResourceArnsByNamespace(beans);
        verify(beans, never()).iterator(); // a finder's service can need whoever holds the finders

        assertEquals(List.of(bucket, accessPoint), finders.of("s3"));
        assertEquals(List.of(key), finders.of("kms"));
        assertEquals(List.of(), finders.of("a caller's word"));
        assertEquals(List.of(), finders.of(null));
        verify(beans).iterator();
    }

    @Test
    void aFinderIsFoundByTheNamespaceItServesNow() {
        StoredResourceArns statement = finder(null);
        when(beans.iterator()).thenReturn(List.of(statement).iterator());
        StoredResourceArnsByNamespace finders = new StoredResourceArnsByNamespace(beans);

        assertEquals(List.of(), finders.of("redshift-data"));
        when(statement.namespace()).thenReturn("redshift-data");
        assertEquals(List.of(statement), finders.of("redshift-data"));
        when(statement.namespace()).thenReturn(null);
        assertEquals(List.of(), finders.of("redshift-data"));
        verify(beans).iterator();
    }

    @Test
    void withoutFindersNothingIsServed() {
        when(beans.isUnsatisfied()).thenReturn(true);
        assertEquals(List.of(), new StoredResourceArnsByNamespace(beans).of("s3"));
        verify(beans, never()).iterator();
        assertEquals(List.of(), new StoredResourceArnsByNamespace(null).of("s3"));
    }

    private static StoredResourceArns finder(String namespace) {
        StoredResourceArns finder = mock(StoredResourceArns.class);
        when(finder.namespace()).thenReturn(namespace);
        return finder;
    }
}
