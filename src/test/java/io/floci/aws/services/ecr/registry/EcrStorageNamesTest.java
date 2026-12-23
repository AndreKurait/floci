package io.floci.aws.services.ecr.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which account and Region a registry name belongs to, for the names that have the form of Floci's storage. */
class EcrStorageNamesTest {

    @Test
    void aNameInTheStorageFormHasItsAccountRegionAndRepository() {
        EcrStorageNames.Scope scope = EcrStorageNames.scopeOf("111111111111/eu-west-1/team/app").orElseThrow();

        assertEquals("111111111111", scope.account());
        assertEquals("eu-west-1", scope.region());
        assertEquals("team/app", scope.repositoryName());
    }

    @Test
    void aRegionOfAnotherPartitionIsAScopeToo() {
        EcrStorageNames.Scope scope = EcrStorageNames.scopeOf("111111111111/us-gov-west-1/app").orElseThrow();

        assertEquals("us-gov-west-1", scope.region());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "app",
            "team/app",
            "111111111111/app",
            "111111111111/us-east-1",
            "111111111111/us-east-1/",
            "11111111111/us-east-1/app",
            "1111111111111/us-east-1/app",
            "11111111111a/us-east-1/app",
            "111111111111/US-EAST-1/app",
            "111111111111//app",
            "/111111111111/us-east-1/app",
            " 111111111111/us-east-1/app"
    })
    void aNameNotInTheStorageFormHasNoScope(String name) {
        assertTrue(EcrStorageNames.scopeOf(name).isEmpty());
        assertFalse(EcrStorageNames.belongsToAnother(name, "000000000000", "us-east-1"));
    }

    @Test
    void aNameBelongsToAnotherWhenItsAccountDiffers() {
        assertTrue(EcrStorageNames.belongsToAnother("111111111111/us-east-1/app", "000000000000", "us-east-1"));
    }

    @Test
    void aNameBelongsToAnotherWhenItsRegionDiffers() {
        assertTrue(EcrStorageNames.belongsToAnother("000000000000/eu-west-1/app", "000000000000", "us-east-1"));
    }

    @Test
    void aNameBelongsToAnotherWhenBothDiffer() {
        assertTrue(EcrStorageNames.belongsToAnother("111111111111/eu-west-1/app", "000000000000", "us-east-1"));
    }

    @Test
    void aNameOfTheSameAccountAndRegionDoesNotBelongToAnother() {
        assertFalse(EcrStorageNames.belongsToAnother("000000000000/us-east-1/app", "000000000000", "us-east-1"));
    }

    @Test
    void aStorageNameIsCheckedAgainstTheAccountAndRegionOfItsFirstTwoSegmentsOnly() {
        assertTrue(EcrStorageNames.belongsToAnother("111111111111/us-east-1/000000000000/us-east-1/app",
                "000000000000", "us-east-1"));
        assertFalse(EcrStorageNames.belongsToAnother("000000000000/us-east-1/111111111111/eu-west-1/app",
                "000000000000", "us-east-1"));
    }
}
