package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BatchJobDefinitionSelectionTest {

    private final BatchService batch = mock(BatchService.class);
    private final RegionResolver resolver = mock(RegionResolver.class);
    private final BatchJobDefinitionSelection selection = new BatchJobDefinitionSelection(batch, resolver);
    private final BatchStoredResourceArns lookup = new BatchStoredResourceArns(batch, selection);

    @Test
    void repeatedAuthorizationAndSubmissionKeepTheFirstRevision() throws Exception {
        when(batch.jobDefinitionArn("job")).thenReturn(Optional.of("revision-one"), Optional.of("revision-two"));
        assertEquals(Optional.of("revision-one"), lookup.findByMembers("job-definition-revision", List.of("job"), "r"));
        assertEquals(Optional.of("revision-one"), lookup.findByMembers("job-definition-revision", List.of("job"), "r"));
        assertEquals("revision-one", selection.forSubmission("job", "r"));
        verify(batch).jobDefinitionArn("job");
    }

    @Test
    void absentDefinitionCannotBecomeAnAuthorizedNewDefinition() throws Exception {
        when(batch.jobDefinitionArn("job")).thenReturn(Optional.empty(), Optional.of("new-revision"));
        assertEquals(Optional.empty(), lookup.findByMembers("job-definition-revision", List.of("job"), "r"));
        assertEquals("ClientException", assertThrows(AwsException.class,
                () -> selection.forSubmission("job", "r")).getErrorCode());
        verify(batch).jobDefinitionArn("job");
    }

    @Test
    void noIamSelectionAndOtherRequestScopesRetainNormalResolution() throws Exception {
        assertEquals("job", selection.forSubmission("job", "r"));
        when(resolver.getAccountId()).thenReturn("first");
        when(batch.jobDefinitionArn("job")).thenReturn(Optional.of("selected"));
        selection.resolve("job", "r");
        assertEquals("job", selection.forSubmission("job", "other-region"));
        when(resolver.getAccountId()).thenReturn("second");
        assertEquals("job", selection.forSubmission("job", "r"));
        assertEquals("job", new BatchJobDefinitionSelection(batch, resolver).forSubmission("job", "r"));
    }

    @Test
    void unrelatedAndIncompleteSelectorsDoNotResolveDefinitions() throws Exception {
        assertTrue(lookup.findByMembers("other", List.of("job"), "r").isEmpty());
        assertTrue(lookup.findByMembers("job-definition-revision", List.of(), "r").isEmpty());
        verifyNoInteractions(batch);
    }
}
