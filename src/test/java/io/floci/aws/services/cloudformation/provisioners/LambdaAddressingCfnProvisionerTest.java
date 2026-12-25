package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The permission-replacement path: a stack update removes the previous statement before adding
 * its replacement, so a rejected replacement must not leave the function with neither. Plus
 * {@code AWS::Lambda::Url}, whose {@code FunctionUrl} attribute is the one a template exports.
 */
@ResourceLock(ParallelLocks.PORTS)
class LambdaAddressingCfnProvisionerTest {

    private static final String REGION = "us-east-1";

    private static final String OWN = "arn:aws:lambda:us-east-1:000000000000:function:shared";
    private static final String THEIRS = "arn:aws:lambda:us-east-1:222222222222:function:shared";
    private static final String OTHER_THEIRS = "arn:aws:lambda:us-east-1:222222222222:function:other";

    private final LambdaService lambda = mock(LambdaService.class);
    private final CfnResourceAccess access = mock(CfnResourceAccess.class);
    private final LambdaAddressingCfnProvisioner provisioner = new LambdaAddressingCfnProvisioner(lambda,
            new CfnLambdaFunctions(lambda, access, new RegionResolver(REGION, "000000000000")));
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AwsException refused = new AwsException("AccessDenied", "not authorized to perform", 403);

    @Test
    void aRejectedPermissionReplacementRestoresThePreviousStatement() {
        Map<String, Object> existing = new LinkedHashMap<>();
        existing.put("Sid", "InvokePermission");
        existing.put("Effect", "Allow");
        existing.put("Principal", Map.of("Service", "s3.amazonaws.com"));
        existing.put("Action", "lambda:InvokeFunction");
        when(lambda.getPolicy(REGION, "app-fn", null))
                .thenReturn(Map.of("policy", Map.of("Statement", List.of(existing))));
        doThrow(new AwsException("InvalidParameterValueException", "bad principal", 400))
                .when(lambda).addPermission(eq(REGION), eq("app-fn"), isNull(), anyMap());

        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("app-fn"), ctx()));

        ArgumentCaptor<Map<String, Object>> restored = ArgumentCaptor.captor();
        verify(lambda).removePermission(REGION, "app-fn", null, "InvokePermission");
        verify(lambda).restorePermissionStatement(eq(REGION), eq("app-fn"), restored.capture());
        assertEquals("InvokePermission", restored.getValue().get("Sid"));
        assertEquals("lambda:InvokeFunction", restored.getValue().get("Action"));
        // The physical id still points at the statement that is actually there.
        assertEquals("app-fn|InvokePermission", r.getPhysicalId());
    }

    @Test
    void aSuccessfulReplacementDoesNotRestoreAnything() {
        Map<String, Object> existing = new LinkedHashMap<>();
        existing.put("Sid", "InvokePermission");
        when(lambda.getPolicy(REGION, "app-fn", null))
                .thenReturn(Map.of("policy", Map.of("Statement", List.of(existing))));

        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");

        provisioner.provision(r, props("app-fn"), ctx());

        verify(lambda).removePermission(REGION, "app-fn", null, "InvokePermission");
        verify(lambda, never()).restorePermissionStatement(anyString(), anyString(), anyMap());
        assertEquals("app-fn|InvokePermission", r.getPhysicalId());
    }

    @Test
    void aFirstCreateHasNothingToRemoveOrRestore() {
        StackResource r = resource();

        provisioner.provision(r, props("app-fn"), ctx());

        verify(lambda, never()).removePermission(anyString(), anyString(), any(), anyString());
        verify(lambda, never()).restorePermissionStatement(anyString(), anyString(), anyMap());
        assertEquals("app-fn|InvokePermission", r.getPhysicalId());
    }

    @Test
    void aTemplateThatCannotBeResolvedLeavesThePreviousStatementOn() {
        // Catches: the previous statement taken off the function before the new one's properties were resolved,
        // so an update that failed there left the function with no statement and nothing recorded to put it back
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            String text = node == null ? null : JsonNodes.asText(node);
            if ("unresolvable".equals(text)) {
                throw new IllegalStateException("cannot resolve");
            }
            return text;
        });
        ProvisionContext unresolvable = new ProvisionContext(engine, REGION, "000000000000", "test-stack");
        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");

        assertThrows(IllegalStateException.class,
                () -> provisioner.provision(r, props("app-fn").put("Principal", "unresolvable"), unresolvable));

        verify(lambda, never()).removePermission(anyString(), anyString(), any(), anyString());
        assertFalse(r.getAttributes().containsKey(CfnRollback.LAMBDA_PERMISSION_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aStatementThatCannotBeReadIsNotTakenOff() {
        AwsException failure = new AwsException("ServiceException", "try again", 500);
        when(lambda.getPolicy(REGION, "app-fn", null)).thenThrow(failure);
        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");

        assertSame(failure, assertThrows(AwsException.class, () -> provisioner.provision(r, props("app-fn"), ctx())));

        verify(lambda, never()).removePermission(anyString(), anyString(), any(), anyString());
    }

    @Test
    void aFunctionThatLostItsPolicyGetsTheNewStatement() {
        when(lambda.getPolicy(REGION, "app-fn", null))
                .thenThrow(new AwsException("ResourceNotFoundException", "no policy", 404));
        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");

        provisioner.provision(r, props("app-fn"), ctx());

        verify(lambda).addPermission(eq(REGION), eq("app-fn"), isNull(), anyMap());
    }

    @Test
    void aRollbackPutsTheRemovedStatementBackOnItsOwnFunction() {
        Map<String, Object> existing = existingStatement();
        when(lambda.getPolicy(REGION, "app-fn", null))
                .thenReturn(Map.of("policy", Map.of("Statement", List.of(existing))));
        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");
        provisioner.provision(r, props("other-fn"), ctx());
        assertEquals("other-fn|InvokePermission", r.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(r));

        // Catches: a rollback that left the statement the update granted on the new function, put the
        // previous one back on the wrong function, or left the physical id naming the function the update chose
        verify(lambda).removePermission(REGION, "other-fn", null, "InvokePermission");
        ArgumentCaptor<Map<String, Object>> restored = ArgumentCaptor.captor();
        verify(lambda).restorePermissionStatement(eq(REGION), eq("app-fn"), restored.capture());
        assertEquals(existing, restored.getValue());
        assertEquals("app-fn|InvokePermission", r.getPhysicalId());
        assertFalse(r.getAttributes().containsKey(CfnRollback.LAMBDA_PERMISSION_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aRollbackOfAPermissionWhoseStatementWasAlreadyGoneOnlyRemovesTheNewOne() {
        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");
        provisioner.provision(r, props("other-fn"), ctx());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(lambda).removePermission(REGION, "other-fn", null, "InvokePermission");
        verify(lambda, never()).restorePermissionStatement(anyString(), anyString(), anyMap());
        assertEquals("app-fn|InvokePermission", r.getPhysicalId());
    }

    @Test
    void aRollbackThatCannotPutTheStatementBackKeepsTheSnapshotToTryAgain() {
        when(lambda.getPolicy(REGION, "app-fn", null))
                .thenReturn(Map.of("policy", Map.of("Statement", List.of(existingStatement()))));
        StackResource r = resource();
        r.setPhysicalId("app-fn|InvokePermission");
        provisioner.provision(r, props("other-fn"), ctx());
        doThrow(new AwsException("ResourceNotFoundException", "function is gone", 404))
                .when(lambda).restorePermissionStatement(anyString(), anyString(), anyMap());

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        // Catches: a snapshot spent before the restore succeeded, which a second rollback then cannot finish
        assertTrue(r.getAttributes().containsKey(CfnRollback.LAMBDA_PERMISSION_UPDATE_SNAPSHOT_ATTR));
        assertEquals("other-fn|InvokePermission", r.getPhysicalId());
    }

    @Test
    void aPermissionWithoutASnapshotHasNothingToRollBack() {
        assertFalse(provisioner.rollbackUpdate(resource()));
    }

    private static Map<String, Object> existingStatement() {
        Map<String, Object> existing = new LinkedHashMap<>();
        existing.put("Sid", "InvokePermission");
        existing.put("Effect", "Allow");
        existing.put("Principal", Map.of("Service", "s3.amazonaws.com"));
        existing.put("Action", "lambda:InvokeFunction");
        return existing;
    }

    @Test
    void everyConditionPropertyReachesAddPermission() {
        // Catches: a template's PrincipalOrgID, FunctionUrlAuthType, EventSourceToken or
        // InvokedViaFunctionUrl dropped, which widens the statement to every caller its principal names
        ObjectNode props = props("app-fn")
                .put("Principal", "*")
                .put("SourceArn", "arn:aws:s3:::test-bucket")
                .put("SourceAccount", "111111111111")
                .put("PrincipalOrgID", "o-1234567890")
                .put("FunctionUrlAuthType", "NONE")
                .put("EventSourceToken", "amzn1.ask.skill.12345678-1234-1234-1234-123456789012")
                .put("InvokedViaFunctionUrl", true);

        provisioner.provision(resource(), props, ctx());

        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.captor();
        verify(lambda).addPermission(eq(REGION), eq("app-fn"), isNull(), request.capture());
        assertEquals(Map.of(
                "StatementId", "InvokePermission",
                "Action", "lambda:InvokeFunction",
                "Principal", "*",
                "SourceArn", "arn:aws:s3:::test-bucket",
                "SourceAccount", "111111111111",
                "PrincipalOrgID", "o-1234567890",
                "FunctionUrlAuthType", "NONE",
                "EventSourceToken", "amzn1.ask.skill.12345678-1234-1234-1234-123456789012",
                "InvokedViaFunctionUrl", true), request.getValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SourceArn", "SourceAccount", "PrincipalOrgID", "FunctionUrlAuthType", "EventSourceToken",
            "InvokedViaFunctionUrl"})
    void aConditionPropertyThatResolvesToNothingIsRefusedBeforeThePreviousStatementGoes(String property) {
        ObjectNode empty = mapper.createObjectNode();
        empty.putArray("Fn::Join").add("").addArray();
        for (JsonNode value : List.of(mapper.getNodeFactory().stringNode(""), mapper.getNodeFactory().stringNode(" "),
                empty)) {
            StackResource r = resource();
            r.setPhysicalId("app-fn|InvokePermission");
            ObjectNode props = props("app-fn");
            props.set(property, value);

            AwsException refused = assertThrows(AwsException.class,
                    () -> provisioner.provision(r, props, engineCtx()), value.toString());

            assertEquals("Property " + property + " cannot be empty.", refused.getMessage());
        }
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SourceArn", "SourceAccount", "PrincipalOrgID", "FunctionUrlAuthType", "EventSourceToken",
            "InvokedViaFunctionUrl"})
    void aConditionPropertyOfNoValueIsLeftOut(String property) {
        ObjectNode props = props("app-fn");
        props.putObject(property).put("Ref", "AWS::NoValue");

        provisioner.provision(resource(), props, engineCtx());

        verify(lambda).addPermission(REGION, "app-fn", null, Map.of("StatementId", "InvokePermission",
                "Action", "lambda:InvokeFunction", "Principal", "s3.amazonaws.com"));
    }

    @Test
    void anInvokedViaFunctionUrlThatIsNoBooleanIsRefused() {
        ObjectNode props = props("app-fn").put("InvokedViaFunctionUrl", "yes");

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, engineCtx()));

        verifyNoInteractions(lambda);
    }

    // ── A function of any account ────────────────────────────────────────────
    // The stack's service role, or the caller, is asked before a statement is read, added or removed on a function,
    // the stack's own as another account's, and the call is made in the account an ARN names.

    private void actInTheNamedAccount() {
        when(lambda.inNamedAccount(eq(REGION), anyString(), any()))
                .thenAnswer(call -> call.<Supplier<Object>>getArgument(2).get());
    }

    @Test
    void aStatementOnAnotherAccountsFunctionIsAskedForAndThenAddedInThatAccount() {
        actInTheNamedAccount();

        provisioner.provision(resource(), props(THEIRS), ctx());

        InOrder order = inOrder(access, lambda);
        order.verify(access).require("lambda:AddPermission", json("{\"StatementId\":\"InvokePermission\","
                + "\"Action\":\"lambda:InvokeFunction\",\"Principal\":\"s3.amazonaws.com\","
                + "\"FunctionName\":\"" + THEIRS + "\"}"), REGION);
        order.verify(lambda).inNamedAccount(eq(REGION), eq(THEIRS), any());
        order.verify(lambda).addPermission(eq(REGION), eq(THEIRS), isNull(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {THEIRS, OWN, "shared"})
    void aRefusedStatementIsNotAddedToAnyFunction(String function) {
        doThrow(refused).when(access).require(eq("lambda:AddPermission"), any(), any());

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props(function), ctx()));

        // Catches: a function, another account's or the stack's own by its ARN or its name, that took the statement
        // because nothing asked: a caller with the right to run the stack alone opening it to another account
        assertSame(refused, thrown);
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {OWN, "shared"})
    void aFunctionOfTheStacksOwnAccountIsAskedForToo(String function) {
        provisioner.provision(resource(), props(function), ctx());

        InOrder order = inOrder(access, lambda);
        order.verify(access).require("lambda:AddPermission", json("{\"StatementId\":\"InvokePermission\","
                + "\"Action\":\"lambda:InvokeFunction\",\"Principal\":\"s3.amazonaws.com\","
                + "\"FunctionName\":\"" + function + "\"}"), REGION);
        order.verify(lambda).addPermission(eq(REGION), eq(function), isNull(), anyMap());
        verify(lambda, never()).inNamedAccount(anyString(), anyString(), any());
    }

    @Test
    void aStatementMovedToAnotherAccountsFunctionIsRefusedBeforeTheOldOneIsRemoved() {
        doThrow(refused).when(access).require(eq("lambda:AddPermission"), any(), any());
        StackResource r = resource();
        r.setPhysicalId("shared|InvokePermission");

        assertSame(refused, assertThrows(AwsException.class, () -> provisioner.provision(r, props(THEIRS), ctx())));

        // Catches: a change of target that took the statement off the function it was on before it was found
        // that the stack may not add one to the function it names now
        verifyNoInteractions(lambda);
        assertEquals("shared|InvokePermission", r.getPhysicalId());
    }

    @ParameterizedTest
    @ValueSource(strings = {THEIRS, OWN, "shared"})
    void aStatementMovedAwayFromAFunctionIsAskedToBeRemovedFromIt(String before) {
        doThrow(refused).when(access).require(eq("lambda:RemovePermission"), any(), any());
        StackResource r = resource();
        r.setPhysicalId(before + "|InvokePermission");

        assertSame(refused, assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("other-fn"), ctx())));

        // Catches: a template that edits the function a statement is on, the stack's own too, with no right to
        // remove it
        verify(access).require("lambda:RemovePermission",
                json("{\"StatementId\":\"InvokePermission\",\"FunctionName\":\"" + before + "\"}"), REGION);
        verifyNoInteractions(lambda);
        assertEquals(before + "|InvokePermission", r.getPhysicalId());
    }

    @Test
    void aStatementMovedBetweenTwoFunctionsOfAnotherAccountIsAskedForOnBoth() {
        actInTheNamedAccount();
        StackResource r = resource();
        r.setPhysicalId(THEIRS + "|InvokePermission");

        provisioner.provision(r, props(OTHER_THEIRS), ctx());

        verify(access).require(eq("lambda:AddPermission"), any(), eq(REGION));
        verify(access).require("lambda:RemovePermission",
                json("{\"StatementId\":\"InvokePermission\",\"FunctionName\":\"" + THEIRS + "\"}"), REGION);
        verify(lambda).removePermission(REGION, THEIRS, null, "InvokePermission");
        verify(lambda).addPermission(eq(REGION), eq(OTHER_THEIRS), isNull(), anyMap());
    }

    @Test
    void aDeleteIsAskedForBeforeTheStatementIsRemoved() {
        actInTheNamedAccount();

        provisioner.delete("AWS::Lambda::Permission", THEIRS + "|InvokePermission", REGION);

        InOrder order = inOrder(access, lambda);
        order.verify(access).require("lambda:RemovePermission",
                json("{\"StatementId\":\"InvokePermission\",\"FunctionName\":\"" + THEIRS + "\"}"), REGION);
        order.verify(lambda).inNamedAccount(eq(REGION), eq(THEIRS), any());
        order.verify(lambda).removePermission(REGION, THEIRS, null, "InvokePermission");
    }

    @ParameterizedTest
    @ValueSource(strings = {THEIRS, OWN, "shared"})
    void aRefusedDeleteIsNotTakenForAStatementAlreadyGone(String function) {
        doThrow(refused).when(access).require(eq("lambda:RemovePermission"), any(), any());

        // Catches: the refusal swallowed as "already gone", so the stack deletes a resource it never removed
        assertSame(refused, assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Lambda::Permission", function + "|InvokePermission", REGION)));
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {OWN, "shared"})
    void aDeleteOnTheStacksOwnFunctionIsAskedForBeforeTheStatementIsRemoved(String function) {
        provisioner.delete("AWS::Lambda::Permission", function + "|InvokePermission", REGION);

        InOrder order = inOrder(access, lambda);
        order.verify(access).require("lambda:RemovePermission",
                json("{\"StatementId\":\"InvokePermission\",\"FunctionName\":\"" + function + "\"}"), REGION);
        order.verify(lambda).removePermission(REGION, function, null, "InvokePermission");
    }

    @ParameterizedTest
    @ValueSource(strings = {THEIRS, OWN})
    void aStatementPutBackAfterARejectedAddIsAskedForAsAnAdd(String function) {
        actInTheNamedAccount();
        when(lambda.getPolicy(REGION, function, null))
                .thenReturn(Map.of("policy", Map.of("Statement", List.of(existingStatement()))));
        doThrow(new AwsException("InvalidParameterValueException", "bad principal", 400))
                .when(lambda).addPermission(eq(REGION), eq(function), isNull(), anyMap());
        StackResource r = resource();
        r.setPhysicalId(function + "|InvokePermission");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props(function), ctx()));

        // Once for the statement the template asks for, once for the one put back: here the same
        verify(access, times(2)).require("lambda:AddPermission", json("{\"StatementId\":\"InvokePermission\","
                + "\"Action\":\"lambda:InvokeFunction\",\"Principal\":\"s3.amazonaws.com\","
                + "\"FunctionName\":\"" + function + "\"}"), REGION);
        verify(lambda).restorePermissionStatement(eq(REGION), eq(function), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {THEIRS, OWN})
    void aStatementTheStackMayNotPutBackIsNotPutBack(String function) {
        actInTheNamedAccount();
        when(lambda.getPolicy(REGION, function, null))
                .thenReturn(Map.of("policy", Map.of("Statement", List.of(existingStatement()))));
        AwsException rejected = new AwsException("InvalidParameterValueException", "bad principal", 400);
        doThrow(rejected).when(lambda).addPermission(eq(REGION), eq(function), isNull(), anyMap());
        // The add is allowed, the put back is not: the grant that allowed it was withdrawn meanwhile
        doNothing().doThrow(refused).when(access).require(eq("lambda:AddPermission"), any(), any());
        StackResource r = resource();
        r.setPhysicalId(function + "|InvokePermission");

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props(function), ctx()));

        assertSame(rejected, thrown);
        assertEquals(List.of(refused), List.of(thrown.getSuppressed()));
        verify(lambda, never()).restorePermissionStatement(anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @CsvSource({THEIRS + ",shared", OWN + ",other-fn"})
    void aRollbackThatMayNotPutTheStatementBackOnItsFunctionKeepsTheSnapshot(String before, String after) {
        actInTheNamedAccount();
        when(lambda.getPolicy(REGION, before, null))
                .thenReturn(Map.of("policy", Map.of("Statement", List.of(existingStatement()))));
        StackResource r = resource();
        r.setPhysicalId(before + "|InvokePermission");
        provisioner.provision(r, props(after), ctx());
        doThrow(refused).when(access).require(eq("lambda:AddPermission"), any(), any());

        assertSame(refused, assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r)));

        assertTrue(r.getAttributes().containsKey(CfnRollback.LAMBDA_PERMISSION_UPDATE_SNAPSHOT_ATTR));
        verify(lambda, never()).restorePermissionStatement(anyString(), anyString(), anyMap());
    }

    private ProvisionContext engineCtx() {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", REGION, "test-stack",
                mapper, null), REGION, "000000000000", "test-stack");
    }

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, REGION, "000000000000", "test-stack");
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("InvokePermission");
        r.setResourceType("AWS::Lambda::Permission");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ObjectNode props(String functionName) {
        return mapper.createObjectNode()
                .put("FunctionName", functionName)
                .put("Action", "lambda:InvokeFunction")
                .put("Principal", "s3.amazonaws.com");
    }

    // ── AWS::Lambda::Url ─────────────────────────────────────────────────────

    private static final String FN_ARN = "arn:aws:lambda:us-east-1:000000000000:function:app-fn";

    private StackResource urlResource() {
        StackResource r = new StackResource();
        r.setLogicalId("AppFnLambdaFunctionUrl");
        r.setResourceType("AWS::Lambda::Url");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private LambdaUrlConfig urlConfig(String functionArn) {
        LambdaUrlConfig config = new LambdaUrlConfig();
        config.setFunctionArn(functionArn);
        config.setFunctionUrl("http://abc123.lambda-url.us-east-1.localhost:4566/");
        return config;
    }

    private void noExistingUrlConfig() {
        doThrow(new AwsException("ResourceNotFoundException", "Function URL config not found", 404))
                .when(lambda).getFunctionUrlConfig(anyString(), anyString(), any());
    }

    @Test
    void urlPublishesTheFunctionUrlAttribute() {
        noExistingUrlConfig();
        when(lambda.createFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenReturn(urlConfig(FN_ARN));
        StackResource r = urlResource();

        provisioner.provision(r, mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN)
                .put("AuthType", "NONE"), ctx());

        // Without the attribute, Fn::GetAtt resolves to the literal "LogicalId.FunctionUrl" and
        // that string is what a stack export hands out in place of a URL.
        assertEquals("http://abc123.lambda-url.us-east-1.localhost:4566/",
                r.getAttributes().get("FunctionUrl"));
        assertEquals(FN_ARN, r.getAttributes().get("FunctionArn"));
        assertEquals(FN_ARN, r.getPhysicalId());
    }

    @Test
    void urlUpdatesTheConfigTheTargetAlreadyHas() {
        when(lambda.getFunctionUrlConfig(REGION, FN_ARN, null)).thenReturn(urlConfig(FN_ARN));
        when(lambda.updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenReturn(urlConfig(FN_ARN));
        StackResource r = urlResource();
        r.setPhysicalId(FN_ARN);

        provisioner.provision(r, mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN)
                .put("AuthType", "AWS_IAM"), ctx());

        // CreateFunctionUrlConfig answers 409 for a function that already has one, so a re-deploy
        // has to update rather than create.
        verify(lambda).updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap());
        verify(lambda, never()).createFunctionUrlConfig(anyString(), anyString(), any(), anyMap());
    }

    @Test
    void aUrlOfAnotherResourceIsNotTakenOver() {
        when(lambda.getFunctionUrlConfig(REGION, FN_ARN, null)).thenReturn(urlConfig(FN_ARN));
        when(lambda.createFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenThrow(new AwsException("ResourceConflictException", "exists", 409));

        assertThrows(AwsException.class, () -> provisioner.provision(urlResource(), mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE"), ctx()));

        // Updated in place of that, the function would lose a URL the stack did not make once the stack goes.
        verify(lambda, never()).updateFunctionUrlConfig(anyString(), anyString(), any(), anyMap());
    }

    @Test
    void aRollbackGivesTheUrlTheConfigurationItHad() {
        LambdaUrlConfig before = urlConfig(FN_ARN);
        before.setAuthType("AWS_IAM");
        when(lambda.getFunctionUrlConfig(REGION, FN_ARN, null)).thenReturn(before);
        when(lambda.updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenReturn(urlConfig(FN_ARN));
        StackResource r = urlResource();
        r.setPhysicalId(FN_ARN);
        provisioner.provision(r, mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE"), ctx());

        assertTrue(provisioner.rollbackUpdate(r));
        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<LambdaUrlConfig> restored = ArgumentCaptor.captor();
        verify(lambda).restoreFunctionUrlConfig(eq(REGION), eq(FN_ARN), restored.capture());
        assertEquals("AWS_IAM", restored.getValue().getAuthType());
    }

    @Test
    void aUrlIsNotGivenBackWhatACommittedUpdateChanged() {
        when(lambda.getFunctionUrlConfig(REGION, FN_ARN, null)).thenReturn(urlConfig(FN_ARN));
        when(lambda.updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenReturn(urlConfig(FN_ARN));
        StackResource r = urlResource();
        r.setPhysicalId(FN_ARN);
        provisioner.provision(r, mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE"), ctx());

        provisioner.completeUpdate(r);
        assertTrue(provisioner.rollbackUpdate(r));

        verify(lambda, never()).restoreFunctionUrlConfig(anyString(), anyString(), any());
    }

    @Test
    void urlMovedToAnotherFunctionLeavesTheDisplacedOneUntilTheUpdateCommits() {
        String newArn = "arn:aws:lambda:us-east-1:000000000000:function:other-fn";
        noExistingUrlConfig();
        when(lambda.createFunctionUrlConfig(eq(REGION), eq(newArn), isNull(), anyMap()))
                .thenReturn(urlConfig(newArn));
        StackResource r = urlResource();
        r.setPhysicalId(FN_ARN);
        ProvisionContext update = new ProvisionContext(ctx().engine(), REGION, "000000000000",
                "test-stack", FN_ARN);

        provisioner.provision(r, mapper.createObjectNode()
                .put("TargetFunctionArn", newArn)
                .put("AuthType", "NONE"), update);

        // TargetFunctionArn is create-only. The engine records the replaced URL and deletes it with the
        // commit: a rollback finds it with the address it had.
        verify(lambda, never()).deleteFunctionUrlConfig(anyString(), anyString(), any());
        assertEquals(newArn, r.getPhysicalId());
    }

    @Test
    void urlCorsArrivesTypedNotStringified() {
        noExistingUrlConfig();
        when(lambda.createFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenReturn(urlConfig(FN_ARN));
        CloudFormationTemplateEngine engine = ctx().engine();
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            List<String> values = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(element -> values.add(element.asString()));
            }
            return values;
        });
        ProvisionContext ctx = new ProvisionContext(engine, REGION, "000000000000", "test-stack");
        ObjectNode props = mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN)
                .put("AuthType", "NONE");
        ObjectNode cors = props.putObject("Cors");
        cors.put("AllowCredentials", true).put("MaxAge", 600);
        cors.putArray("AllowOrigins").add("https://app.example.com");
        cors.putArray("AllowMethods").add("GET").add("POST");

        provisioner.provision(urlResource(), props, ctx);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.captor();
        verify(lambda).createFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), captor.capture());
        Map<String, Object> cfg = (Map<String, Object>) captor.getValue().get("Cors");
        // The service reads these with Boolean.TRUE.equals and an int coercion: the resolved
        // strings a scalar resolve hands back would read as false and 0.
        assertEquals(Boolean.TRUE, cfg.get("AllowCredentials"));
        assertEquals(600, cfg.get("MaxAge"));
        assertEquals(List.of("https://app.example.com"), cfg.get("AllowOrigins"));
        assertEquals(List.of("GET", "POST"), cfg.get("AllowMethods"));
    }

    @Test
    void anUpdateThatDroppedCorsClearsIt() {
        when(lambda.getFunctionUrlConfig(REGION, FN_ARN, null)).thenReturn(urlConfig(FN_ARN));
        when(lambda.updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenReturn(urlConfig(FN_ARN));
        StackResource r = urlResource();
        r.setPhysicalId(FN_ARN);

        provisioner.provision(r, mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN)
                .put("AuthType", "NONE"), ctx());

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.captor();
        verify(lambda).updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), captor.capture());
        // UpdateFunctionUrlConfig clears the policy only for a Cors member that is present and
        // null; omitting it left the rules the template no longer declares in force.
        assertTrue(captor.getValue().containsKey("Cors"));
        assertNull(captor.getValue().get("Cors"));
    }

    @Test
    void anUpdateThatDroppedInvokeModeSetsItBackToBuffered() {
        ObjectNode before = mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE").put("InvokeMode", "RESPONSE_STREAM");
        ObjectNode after = mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE");

        Map<String, Object> request = provisionUrlUpdate(before, after);

        // Left out of the request, the URL would keep the streaming mode the template no longer declares.
        assertEquals("BUFFERED", request.get("InvokeMode"));
    }

    @Test
    void anUpdateThatStillDeclaresInvokeModeSendsIt() {
        ObjectNode before = mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE").put("InvokeMode", "BUFFERED");
        ObjectNode after = mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE").put("InvokeMode", "RESPONSE_STREAM");

        assertEquals("RESPONSE_STREAM", provisionUrlUpdate(before, after).get("InvokeMode"));
    }

    @Test
    void anUpdateNeverTouchesAnInvokeModeNoTemplateDeclared() {
        ObjectNode before = mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "NONE");
        ObjectNode after = mapper.createObjectNode()
                .put("TargetFunctionArn", FN_ARN).put("AuthType", "AWS_IAM");

        assertFalse(provisionUrlUpdate(before, after).containsKey("InvokeMode"));
    }

    private Map<String, Object> provisionUrlUpdate(ObjectNode before, ObjectNode after) {
        when(lambda.getFunctionUrlConfig(REGION, FN_ARN, null)).thenReturn(urlConfig(FN_ARN));
        when(lambda.updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), anyMap()))
                .thenReturn(urlConfig(FN_ARN));
        StackResource r = urlResource();
        r.setPhysicalId(FN_ARN);
        ProvisionContext update = new ProvisionContext(ctx().engine(), REGION, "000000000000",
                "test-stack", FN_ARN, event -> { }, before);

        provisioner.provision(r, after, update);

        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.captor();
        verify(lambda).updateFunctionUrlConfig(eq(REGION), eq(FN_ARN), isNull(), captor.capture());
        return captor.getValue();
    }

    @Test
    void urlWithoutATargetIsRefused() {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(urlResource(),
                mapper.createObjectNode().put("AuthType", "NONE"), ctx()));

        assertTrue(e.getMessage().contains("TargetFunctionArn"), e.getMessage());
        verify(lambda, never()).createFunctionUrlConfig(anyString(), anyString(), any(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {THEIRS, THEIRS + ":live", "222222222222:function:shared"})
    void aUrlOfAnotherAccountsFunctionIsRefusedBeforeAnythingIsReadOrWritten(String target) {
        StackResource r = urlResource();
        r.setPhysicalId(OWN);
        ProvisionContext update = new ProvisionContext(ctx().engine(), REGION, "000000000000", "test-stack", OWN);

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("TargetFunctionArn", target).put("AuthType", "NONE"), update));

        // Catches: the URL given to the stack's own function of that name, or the previous one taken away first
        assertTrue(e.getMessage().contains(target), e.getMessage());
        verifyNoInteractions(lambda);
        assertEquals(OWN, r.getPhysicalId());
    }

    @Test
    void urlDeleteRemovesTheConfigTheArnPointsAt() {
        provisioner.delete("AWS::Lambda::Url", FN_ARN, REGION);

        // A qualified ARN parses back into function and qualifier, so the physical id is enough.
        verify(lambda).deleteFunctionUrlConfig(REGION, FN_ARN, null);
    }

    @Test
    void urlDeleteToleratesAnAlreadyGoneConfig() {
        doThrow(new AwsException("ResourceNotFoundException", "not found", 404))
                .when(lambda).deleteFunctionUrlConfig(REGION, FN_ARN, null);

        provisioner.delete("AWS::Lambda::Url", FN_ARN, REGION);
    }

    @Test
    void urlDeletePropagatesARealFailure() {
        doThrow(new AwsException("ResourceConflictException", "update in progress", 409))
                .when(lambda).deleteFunctionUrlConfig(REGION, FN_ARN, null);

        assertThrows(AwsException.class, () -> provisioner.delete("AWS::Lambda::Url", FN_ARN, REGION));
    }
}
