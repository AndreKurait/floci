package io.floci.aws.core.common;

import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequiredMembersTest {

    private static final RequiredMembers QUOTED =
            new RequiredMembers("kinesisanalyticsv2", "ValidationException", Violations.QUOTED, false);
    private static final RequiredMembers WITHOUT_VALUES =
            new RequiredMembers("codepipeline", "ValidationException", Violations.WITHOUT_VALUES, true);

    @Test
    void aCompleteRequestIsTakenAndGivenBack() {
        JsonNode request = json("{\"ApplicationName\":\"app\",\"SnapshotName\":\"\"}");

        assertSame(request, QUOTED.checked("CreateApplicationSnapshot", request));
    }

    @Test
    void everyMemberLeftOutOrNullIsNamedInTheModelsOrder() {
        AwsException refused = assertThrows(AwsException.class,
                () -> QUOTED.checked("CreateApplicationSnapshot", json("{\"SnapshotName\":null}")));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("2 validation errors detected: Value null at 'applicationName' failed to satisfy constraint: "
                + "Member must not be null; Value null at 'snapshotName' failed to satisfy constraint: "
                + "Member must not be null", refused.getMessage());
    }

    @Test
    void aServiceThatWritesNoValueNamesTheMemberAlone() {
        AwsException refused = assertThrows(AwsException.class, () -> WITHOUT_VALUES.checked("PutActionRevision",
                json("{\"pipelineName\":\"p\",\"stageName\":\"s\",\"actionRevision\":{}}")));

        assertEquals("1 validation error detected: Value at 'actionName' failed to satisfy constraint: "
                + "Member must not be null", refused.getMessage());
    }

    @Test
    void anOperationTheModelDoesNotHaveIsTheCallersMistake() {
        assertThrows(IllegalArgumentException.class, () -> QUOTED.checked("CreateAplication", json("{}")));
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
