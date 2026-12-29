package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * CreateStackInstances with a Region no partition publishes is a ValidationError naming the first such Region, and the
 * whole call is refused even when a published Region comes first (measured on AWS, us-east-1, 2026-12-17).
 */
class StackSetUnknownRegionTest {

    private static final String SET = "regions";
    private static final String ACCOUNT = "000000000000";
    private StackSetService service;

    @BeforeEach
    void setUp() {
        service = new StackSetService(mock(CloudFormationService.class), new InMemoryStorageFactory(ACCOUNT), null,
                new RegionResolver("us-east-1", ACCOUNT), AllowingAuthorizers.allowStackRoles());
        service.createStackSet(SET, "{\"Resources\":{}}", null, null, null, null);
    }

    @Test
    void anUnknownRegionIsRefusedInAwsWords() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createStackInstances(SET, List.of(ACCOUNT), List.of("local-1")));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Region local-1 is not supported", refused.getMessage());
    }

    @Test
    void thePublishedRegionBeforeItDoesNotSaveTheCall() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createStackInstances(SET, List.of(ACCOUNT), List.of("us-east-1", "foo")));

        assertEquals("Region foo is not supported", refused.getMessage());
    }

    @Test
    void deleteAndDescribeStackInstancesRefuseAnUnknownRegionToo() {
        AwsException deleted = assertThrows(AwsException.class,
                () -> service.deleteStackInstances(SET, List.of(ACCOUNT), List.of("local-1"), true));
        AwsException described = assertThrows(AwsException.class,
                () -> service.describeStackInstance(SET, ACCOUNT, "foo"));

        assertEquals("ValidationError", deleted.getErrorCode());
        assertEquals("Region local-1 is not supported", deleted.getMessage());
        assertEquals("ValidationError", described.getErrorCode());
        assertEquals("Region foo is not supported", described.getMessage());
    }

    @Test
    void listStackInstancesTakesTheRegionAsAFilterAndAnswersAnEmptyList() {
        assertEquals(List.of(), service.listStackInstances(SET, null, "local-1"));
    }

    @Test
    void aPublishedRegionWithNoInstanceIsStillNotFound() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.describeStackInstance(SET, ACCOUNT, "us-east-1"));

        assertEquals("StackInstanceNotFoundException", missing.getErrorCode());
    }
}
