package io.floci.aws.testing;

import io.floci.aws.core.common.IamConditionContextResolver;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A condition-key resolver for tests whose resources hold no keys: each context comes back as it went in. */
public final class NoResourceKeys {

    private NoResourceKeys() {
    }

    public static IamConditionContextResolver resolver() {
        IamConditionContextResolver resolver = mock(IamConditionContextResolver.class);
        when(resolver.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        return resolver;
    }
}
