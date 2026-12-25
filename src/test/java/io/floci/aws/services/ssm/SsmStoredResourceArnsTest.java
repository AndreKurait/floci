package io.floci.aws.services.ssm;

import io.floci.aws.services.ssm.session.SsmSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsmStoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:ssm:us-east-1:000000000000:association/0a1b2c3d";

    private SsmService ssm;
    private SsmStoredResourceArns arns;

    @BeforeEach
    void setUp() {
        ssm = mock(SsmService.class);
        // The agents' session service of this package shares its simple name with the one imported.
        arns = new SsmStoredResourceArns(ssm, mock(SsmPatchBaselineService.class), mock(SsmSessionService.class),
                mock(io.floci.aws.services.ssm.SsmSessionService.class));
        when(ssm.associationArnOf("MyDoc", "i-12345", REGION)).thenReturn(Optional.of(ARN));
    }

    @Test
    void aNameAndAnInstanceFindTheAssociationTheyAreHeldFor() {
        assertEquals(Optional.of(ARN),
                arns.findByMembers("association", List.of("Name", "InstanceId"), List.of("MyDoc", "i-12345"), REGION));
    }

    @Test
    void theMembersAreReadByTheirPathsNotByTheirOrder() {
        assertEquals(Optional.of(ARN),
                arns.findByMembers("association", List.of("InstanceId", "Name"), List.of("i-12345", "MyDoc"), REGION));
    }

    @Test
    void aPairNoAssociationIsHeldForFindsNone() {
        assertEquals(Optional.empty(),
                arns.findByMembers("association", List.of("Name", "InstanceId"), List.of("MyDoc", "i-99999"), REGION));
    }

    @Test
    void aNameOrInstanceLeftEmptyFindsNoneAndIsNotLookedUp() {
        assertEquals(Optional.empty(),
                arns.findByMembers("association", List.of("Name", "InstanceId"), List.of("", "i-12345"), REGION));
        assertEquals(Optional.empty(),
                arns.findByMembers("association", List.of("Name", "InstanceId"), List.of("MyDoc", ""), REGION));
        verify(ssm, never()).associationArnOf(anyString(), anyString(), anyString());
    }

    @Test
    void membersOtherThanANameAndAnInstanceAreNotReadAsOnes() {
        assertEquals(Optional.empty(),
                arns.findByMembers("association", List.of("Name", "AssociationVersion"), List.of("MyDoc", "1"),
                        REGION));
        assertEquals(Optional.empty(),
                arns.findByMembers("document", List.of("Name", "InstanceId"), List.of("MyDoc", "i-12345"), REGION));
        verify(ssm, never()).associationArnOf(anyString(), anyString(), anyString());
    }
}
