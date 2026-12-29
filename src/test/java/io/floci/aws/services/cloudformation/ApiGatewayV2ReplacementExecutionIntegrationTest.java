package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** An update that gives an API's child another {@code ApiId} or name makes a new child and removes the old one. */
@QuarkusTest
class ApiGatewayV2ReplacementExecutionIntegrationTest extends ApiGatewayV2StackFixture {

    @ParameterizedTest
    @EnumSource
    void changedApiIdReplacesChildInNewApi(Child child) {
        String first = createApi();
        String second = createApi();
        create(child.template(quoted(first), "initial"));
        String original = physicalId("Child");

        update(child.template(quoted(second), "updated"), "UPDATE_COMPLETE");

        String current = physicalId("Child");
        if (child == Child.STAGE) {
            assertEquals("prod", current);
        } else {
            assertNotEquals(original, current);
        }
        assertEquals(List.of(current), child.idsIn(second, api));
        assertEquals(List.of(), child.idsIn(first, api));
    }

    @ParameterizedTest
    @EnumSource
    void laterFailureRestoresOriginalApiChild(Child child) {
        String first = createApi();
        String second = createApi();
        create(child.template(quoted(first), "initial"));
        String original = physicalId("Child");
        String next = child.template(quoted(second), "updated");

        update(failingAfter("Child", next), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(original, physicalId("Child"));
        assertEquals(1, child.idsIn(first, api).size());
        assertEquals(List.of(), child.idsIn(second, api));

        update(next, "UPDATE_COMPLETE");

        assertEquals(List.of(), child.idsIn(first, api));
        assertEquals(1, child.idsIn(second, api).size());
    }

    @Test
    void retainedStageUsesBothApiIdentitiesWithoutChangingRef() {
        String first = createApi();
        String second = createApi();
        create(Child.STAGE.template(quoted(first), "initial"));

        update(Child.STAGE.template(quoted(second), "updated")
                .replace("\"Properties\":", "\"UpdateReplacePolicy\": \"Retain\", \"Properties\":"), "UPDATE_COMPLETE");

        assertEquals("prod", physicalId("Child"));
        assertEquals(List.of("prod"), Child.STAGE.idsIn(first, api));
        assertEquals(List.of("prod"), Child.STAGE.idsIn(second, api));
    }

    @Test
    void changedStageNameReplacesStageWithinApi() {
        String owner = createApi();
        create(Child.STAGE.template(quoted(owner), "initial"));

        update(Child.STAGE.template(quoted(owner), "updated").replace("prod", "next"), "UPDATE_COMPLETE");

        assertEquals("next", physicalId("Child"));
        assertEquals(List.of("next"), Child.STAGE.idsIn(owner, api));
    }

    @Test
    void sameApiDeploymentKeepsPhysicalIdentity() {
        String owner = createApi();
        create(Child.DEPLOYMENT.template(quoted(owner), "initial"));
        String original = physicalId("Child");

        update(Child.DEPLOYMENT.template(quoted(owner), "updated"), "UPDATE_COMPLETE");

        assertEquals(original, physicalId("Child"));
        assertEquals(List.of(original), Child.DEPLOYMENT.idsIn(owner, api));
    }
}
