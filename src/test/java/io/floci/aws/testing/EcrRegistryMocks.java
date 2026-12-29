package io.floci.aws.testing;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** A registry nobody pushed to, for tests of ECR's repositories alone: deleting one starts no container. */
public final class EcrRegistryMocks {

    private EcrRegistryMocks() {
    }

    /** Has the mock {@code registry} name repositories as the running registry does. */
    public static void namesRepositories(EcrRegistryManager registry) {
        when(registry.internalRepoName(anyString(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0) + "/" + call.getArgument(1) + "/" + call.getArgument(2));
        when(registry.getRepositoryUri(anyString(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0) + ".dkr.ecr." + call.getArgument(1) + ".registry.example/"
                        + call.getArgument(2));
    }
}
