package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A replica Region no partition publishes is a ValidationException before the table is read, in the words AWS used on
 * 2026-12-17 (us-east-1): UpdateTable's ReplicaUpdates and CreateGlobalTable's ReplicationGroup.
 */
class DynamoDbUnknownReplicaRegionTest {

    private DynamoDbService service;

    @BeforeEach
    void setUp() {
        service = new DynamoDbService(new InMemoryStorage<>(), null, new RegionResolver("us-east-1", "000000000000"),
                null, null);
    }

    @Test
    void updateTableRefusesAnUnknownReplicaRegionWithTheSupportedList() {
        AwsException refused = assertThrows(AwsException.class, () -> service.validateReplicaUpdates(
                "regiontable", List.of("local-1"), List.of(), List.of(), DynamoDbConsistencyChange.NONE, "us-east-1"));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        String expectedStart = "Region local-1 is not supported. The latest version of global tables are only supported"
                + " in the following regions: [ap-south-2, ap-south-1, eu-south-1, ";
        assertTrue(refused.getMessage().startsWith(expectedStart), refused.getMessage());
        assertTrue(refused.getMessage().endsWith("us-east-2, ap-southeast-7]."), refused.getMessage());
        assertEquals(36, refused.getMessage().substring(refused.getMessage().indexOf('[') + 1).split(", ").length);
    }

    @Test
    void updateTableDoesNotRefuseAPublishedOrPatternAdmittedRegion() {
        for (String replica : List.of("eu-west-1", "eu-fake-9")) {
            AwsException error = assertThrows(AwsException.class, () -> service.validateReplicaUpdates(
                    "regiontable", List.of(replica), List.of(), List.of(), DynamoDbConsistencyChange.NONE, "us-east-1"));
            assertFalse(error.getMessage().contains("is not supported"), error.getMessage());
        }
    }

    @Test
    void createGlobalTableRefusesAnUnknownMemberWithItsPosition() {
        AwsException first = assertThrows(AwsException.class,
                () -> service.createGlobalTable("regiontable", List.of("local-1"), "us-east-1"));
        AwsException second = assertThrows(AwsException.class,
                () -> service.createGlobalTable("regiontable", List.of("us-east-1", "foo"), "us-east-1"));

        assertEquals("ValidationException", first.getErrorCode());
        assertTrue(first.getMessage().startsWith("One or more parameter values were invalid: 1 validation error detected: "
                + "Value 'local-1' at 'replicationGroup.1.member.regionName' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [ap-east-2, sa-east-1, us-gov-west-1, "), first.getMessage());
        assertTrue(first.getMessage().endsWith("eu-central-2, us-isof-east-1, ap-east-1]"), first.getMessage());
        assertEquals(47, first.getMessage().substring(first.getMessage().indexOf("[ap-east-2")
                + 1).split(", ").length);
        assertTrue(second.getMessage().contains("Value 'foo' at 'replicationGroup.2.member.regionName'"),
                second.getMessage());
    }

    @Test
    void updateTableRefusesAnUnknownReplicaToDeleteWithTheSameWords() {
        AwsException refused = assertThrows(AwsException.class, () -> service.validateReplicaUpdates(
                "regiontable", List.of(), List.of("local-1"), List.of(), DynamoDbConsistencyChange.NONE, "us-east-1"));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().startsWith("Region local-1 is not supported. The latest version of global tables"
                + " are only supported in the following regions: ["), refused.getMessage());
    }

    @Test
    void updateGlobalTableNamesTheListAndThePositionOfTheUnknownRegion() {
        AwsException add = assertThrows(AwsException.class, () -> service.updateGlobalTable(
                "regiontable", List.of("us-west-2", "local-1"), List.of(), "us-east-1"));
        AwsException remove = assertThrows(AwsException.class, () -> service.updateGlobalTable(
                "regiontable", List.of(), List.of("foo"), "us-east-1"));

        assertEquals("ValidationException", add.getErrorCode());
        assertTrue(add.getMessage().startsWith("One or more parameter values were invalid: 1 validation error detected: "
                + "Value 'local-1' at 'replicasToAdd.2.member.regionName' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [ap-east-2, "), add.getMessage());
        assertTrue(remove.getMessage().contains("Value 'foo' at 'replicasToRemove.1.member.regionName'"),
                remove.getMessage());
    }
}
