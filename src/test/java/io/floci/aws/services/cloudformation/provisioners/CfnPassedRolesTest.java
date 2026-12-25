package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestChecks.Check;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** When a resource's roles are asked for again. */
class CfnPassedRolesTest {

    private static final String REGION = "eu-west-1";
    private static final String RULE = "events:PutRule";
    private static final String TARGETS = "events:PutTargets";

    private final CfnResourceAccess access = mock(CfnResourceAccess.class);
    private final CfnPassedRoles updating = new CfnPassedRoles(access, false);
    private final CfnPassedRoles restoring = new CfnPassedRoles(access, true);
    private final StackResource resource = new StackResource();

    @BeforeEach
    void enforce() {
        when(access.enforces()).thenReturn(true);
        when(access.passedRoles(anyString(), any(), eq(REGION))).thenAnswer(call -> {
            String role = call.getArgument(1, JsonNode.class).path("RoleArn").asString("");
            return role.isEmpty() ? List.of() : List.of(new Check("iam:PassRole", role, Map.of()));
        });
    }

    @Test
    void theRolesAreAskedForWhenTheResourceIsNewOrChanged() {
        updating.require(resource, true, request("a"), REGION);
        updating.require(resource, true, request("a"), REGION);

        verifyAsked(2);
    }

    @Test
    void theRolesOfAnUnchangedResourceAreNotAskedForAgain() {
        updating.require(resource, true, request("a"), REGION);
        updating.require(resource, false, request("a"), REGION);

        verifyAsked(1);
    }

    @Test
    void anotherRoleIsAskedForThoughTheTemplateDidNotChange() {
        updating.require(resource, true, request("a"), REGION);
        updating.require(resource, false, request("b"), REGION);

        verifyAsked(2);
    }

    /** One made before its roles were remembered, or with enforcement off. */
    @Test
    void theRolesOfAResourceNothingIsRememberedForAreAskedFor() {
        updating.require(resource, false, request("a"), REGION);

        verifyAsked(1);
    }

    @Test
    void aRollbackAsksOnlyForARoleTheResourceDidNotHave() {
        updating.require(resource, true, request("a"), REGION);
        restoring.require(resource, true, request("a"), REGION);
        verifyAsked(1);

        restoring.require(resource, true, request("b"), REGION);
        verifyAsked(2);
    }

    @Test
    void theRolesOfEveryRequestAreRemembered() {
        List<RoleRequest> both = List.of(request(RULE, "a"), request(TARGETS, "b"));
        updating.require(resource, true, both, REGION);
        updating.require(resource, false, both, REGION);

        verifyAsked(1);
        verify(access, times(1)).requirePassedRoles(eq(TARGETS), any(), eq(REGION), any());
        updating.require(resource, false, request("a"), REGION);
        verifyAsked(2);
    }

    @Test
    void aRefusedRoleIsNotRemembered() {
        doThrow(new AwsException("AccessDenied", "no", 403)).when(access)
                .requirePassedRoles(eq(RULE), any(), eq(REGION), any());

        assertThrows(AwsException.class, () -> updating.require(resource, true, request("a"), REGION));

        assertFalse(resource.getAttributes().containsKey(CfnPassedRoles.PASSED_ROLES_ATTR));
    }

    @Test
    void nothingIsReadWithEnforcementOff() {
        when(access.enforces()).thenReturn(false);

        new ProvisionContext(null, REGION, "000000000000", "stack", null, event -> { }, null, null, null, null, null,
                null, updating, null).passRoles(resource, null, request("a"));

        verify(access, never()).passedRoles(any(), any(), any());
        assertEquals(Map.of(), resource.getAttributes());
    }

    /** Its provisioner reads the attributes from before the update once the update's own roles are remembered. */
    @Test
    void aReplacedResourceThatIsBackRemembersTheRolesItHad() {
        resource.setLogicalId("Rule");
        resource.setResourceType("AWS::Events::Rule");
        resource.setPhysicalId("former");
        resource.getAttributes().put(CfnPassedRoles.PASSED_ROLES_ATTR, "a{}");
        ProvisionContext ctx = new ProvisionContext(null, REGION, "000000000000", "stack", "former", event -> { },
                null, null, null, null, null, null, updating, null);

        ctx.passRoles(resource, null, request("b"));
        Map<String, String> read = new HashMap<>(resource.getAttributes());
        resource.setPhysicalId("replacement");
        ReplacementCleanup.record(resource, ctx, read);
        assertEquals("b{}", resource.getAttributes().get(CfnPassedRoles.PASSED_ROLES_ATTR));

        assertTrue(ReplacementCleanup.rollback(resource, (type, id, region) -> { }));
        assertEquals("a{}", resource.getAttributes().get(CfnPassedRoles.PASSED_ROLES_ATTR));
    }

    private static List<RoleRequest> request(String role) {
        return List.of(request(RULE, role));
    }

    private static RoleRequest request(String operation, String role) {
        return new RoleRequest(operation, JsonNodeFactory.instance.objectNode().put("RoleArn", role));
    }

    private void verifyAsked(int times) {
        verify(access, times(times)).requirePassedRoles(eq(RULE), any(), eq(REGION), any());
    }
}
