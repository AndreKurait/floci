package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaAliasStore;
import io.floci.aws.services.lambda.LambdaConcurrencyLimiter;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.LambdaTargetResolver;
import io.floci.aws.services.lambda.ProvisionedAllocationRetiringException;
import io.floci.aws.services.lambda.ProvisionedConcurrencyPool;
import io.floci.aws.services.lambda.WarmPool;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.services.cloudformation.CfnResourceAccesses.uncheckedFunctions;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The Lambda Version/Alias CFN provisioner in isolation. Covers the two paths the SAM
 * integration test cannot reach: the already-exists fallback, and delete.
 */
class LambdaVersionAliasCfnProvisionerTest {

    private static final String ALIAS_ARN =
            "arn:aws:lambda:us-east-1:000000000000:function:my-fn:production";

    private static final String OTHERS_FUNCTION = "arn:aws:lambda:us-east-1:111111111111:function:my-fn";

    private static final String RUNTIME_ARN =
            "arn:aws:lambda:us-east-1::runtime:8eeff65f6809a3ce81507fe733fe09b835899b99481ba22fd75b5a7338290ec1";

    private final LambdaService lambda = mock(LambdaService.class);
    private final CfnLambdaFunctions functions = uncheckedFunctions(lambda);
    private final ProvisionedConcurrencyPool concurrency = mock(ProvisionedConcurrencyPool.class);
    private final LambdaAliasDeployment deployments = mock(LambdaAliasDeployment.class);
    private final LambdaVersionAliasCfnProvisioner provisioner = new LambdaVersionAliasCfnProvisioner(
            lambda, functions, concurrency, deployments);
    private final TestTime time = TestTime.create();
    private final LambdaVersionAliasCfnProvisioner timed = new LambdaVersionAliasCfnProvisioner(
            lambda, functions, concurrency, deployments, time::nanoTime, time::sleepAdvancing);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void provisionedAllocationsBecomeReady() {
        when(concurrency.get(any(), any(), any(), any())).thenReturn(provisionedStatus("READY", null));
        when(concurrency.put(any(), any(), any(), anyInt(), any())).thenReturn(provisionedStatus("READY", null));
        when(lambda.getAlias(any(), any(), any())).thenThrow(
                new AwsException("ResourceNotFoundException", "Alias not found", 404));
    }

    private static ProvisionedConcurrencyPool.Status provisionedStatus(String status, String reason) {
        return new ProvisionedConcurrencyPool.Status(2, "READY".equals(status) ? 2 : 0, 0, status, reason,
                "2026-12-10T00:00:00Z");
    }

    private ProvisionContext ctx() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "000000000000", "my-stack");
    }

    private LambdaService.PublishedVersion published() {
        return new LambdaService.PublishedVersion(publishedVersion(), true);
    }

    private LambdaService.PublishedVersion found() {
        return new LambdaService.PublishedVersion(publishedVersion(), false);
    }

    private LambdaFunction publishedVersion() {
        LambdaFunction version = new LambdaFunction();
        version.setFunctionName("my-fn");
        version.setVersion("3");
        version.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:my-fn:3");
        return version;
    }

    private LambdaAlias alias(String functionVersion) {
        LambdaAlias alias = new LambdaAlias();
        alias.setName("production");
        alias.setFunctionName("my-fn");
        alias.setFunctionVersion(functionVersion);
        alias.setAliasArn(ALIAS_ARN);
        return alias;
    }

    @Test
    void versionSetsPhysicalIdAndGetAttAttributes() {
        when(lambda.publishVersionOrLast(eq("us-east-1"), eq("my-fn"), isNull(), isNull())).thenReturn(published());

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");

        provisioner.provision(r, props, ctx());

        // Ref -> qualified ARN, GetAtt Version -> the number the Alias resource references.
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:my-fn:3", r.getPhysicalId());
        assertEquals("3", r.getAttributes().get("Version"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:my-fn:3",
                r.getAttributes().get("FunctionArn"));
    }

    @Test
    void versionPassesTheCodeSha256AsThePublishPrecondition() {
        when(lambda.publishVersionOrLast("us-east-1", "my-fn", "release", "abc123=")).thenReturn(published());
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.put("Description", "release");
        props.put("CodeSha256", "abc123=");
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");

        provisioner.provision(r, props, ctx());

        verify(lambda).publishVersionOrLast("us-east-1", "my-fn", "release", "abc123=");
        assertEquals("3", r.getAttributes().get("Version"));
    }

    @Test
    void aCodeSha256TheFunctionNoLongerMatchesFailsTheVersion() {
        when(lambda.publishVersionOrLast("us-east-1", "my-fn", null, "stale")).thenThrow(new AwsException(
                "InvalidParameterValueException", "CodeSHA256 (stale) is different from current CodeSHA256 in $LATEST",
                400));
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.put("CodeSha256", "stale");
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertNull(r.getPhysicalId());
    }

    /** A name and an ARN of one function are the same FunctionName, so nothing is published again. */
    @Test
    void anUpdateThatOnlyNamesTheFunctionAnotherWayKeepsTheVersion() throws Exception {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:my-fn";
        LambdaFunction current = new LambdaFunction();
        current.setFunctionArn(function);
        when(lambda.getFunction("us-east-1", function)).thenReturn(current);
        when(lambda.listVersionsByFunction("us-east-1", function)).thenReturn(List.of(versionNumbered("3")));
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        r.setPhysicalId(function + ":3");

        provisioner.provision(r, mapper.createObjectNode().put("FunctionName", function), ProvisionContexts.update(
                "us-east-1", "000000000000", "my-stack", function + ":3", "{\"FunctionName\": \"my-fn\"}"));

        assertEquals(function + ":3", r.getPhysicalId());
        verify(lambda, never()).publishVersionOrLast(any(), any(), any(), any());
        verify(lambda, never()).publishChangedVersionOrLast(any(), any(), any(), any());
    }

    @Test
    void versionWithoutFunctionNameFails() {
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        assertThrows(IllegalArgumentException.class,
                () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
        verifyNoInteractions(lambda);
    }

    private LambdaFunction versionNumbered(String number) {
        LambdaFunction version = new LambdaFunction();
        version.setFunctionName("my-fn");
        version.setVersion(number);
        return version;
    }

    private ObjectNode versionProperties() throws Exception {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.set("ProvisionedConcurrencyConfig", mapper.readTree("{\"ProvisionedConcurrentExecutions\":2}"));
        return props;
    }

    @Test
    void versionProvisionedConcurrencyIsAllocatedOnThePublishedVersion() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(published());
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");

        provisioner.provision(r, versionProperties(), ctx());

        verify(concurrency).put("us-east-1", "my-fn", "3", 2, "000000000000");
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:my-fn:3", r.getPhysicalId());
    }

    @Test
    void versionWaitsForItsProvisionedConcurrencyToBecomeReady() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(published());
        when(concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000"))
                .thenReturn(capacity("IN_PROGRESS", 0, null));
        when(concurrency.get("us-east-1", "my-fn", "3", "000000000000")).thenReturn(capacity("READY", 2, null));

        timed.provision(resource("AWS::Lambda::Version", "MyFuncVersion"), versionProperties(), ctx());

        verify(concurrency).get("us-east-1", "my-fn", "3", "000000000000");
        assertEquals(TestTime.DEFAULT_START.plusMillis(200), time.now(), "one 200 ms poll");
    }

    @Test
    void versionRuntimePolicyIsPutOnThePublishedVersion() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(published());
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.set("RuntimePolicy", mapper.readTree(
                "{\"UpdateRuntimeOn\":\"Manual\",\"RuntimeVersionArn\":\"" + RUNTIME_ARN + "\"}"));

        provisioner.provision(resource("AWS::Lambda::Version", "MyFuncVersion"), props, ctx());

        verify(lambda).putRuntimeManagementConfig("us-east-1", "my-fn", "3", "Manual", RUNTIME_ARN);
        verify(concurrency, never()).put(any(), any(), any(), anyInt(), any());
    }

    @Test
    void aRuntimePolicyTheServiceRefusesFailsBeforeAnythingIsPublished() throws Exception {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.set("RuntimePolicy", mapper.readTree("{\"UpdateRuntimeOn\":\"Sometimes\"}"));

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::Lambda::Version", "MyFuncVersion"), props, ctx()));

        verify(lambda, never()).publishVersionOrLast(any(), any(), any(), any());
        verifyNoInteractions(concurrency);
    }

    @Test
    void aRuntimePolicyThatIsNotAnObjectFailsBeforeAnythingIsPublished() throws Exception {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.put("RuntimePolicy", "Auto");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::Lambda::Version", "MyFuncVersion"), props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(lambda, never()).publishVersionOrLast(any(), any(), any(), any());
    }

    @Test
    void versionProvisionedConcurrencyWithoutExecutionsFailsBeforeAnythingIsPublished() throws Exception {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.set("ProvisionedConcurrencyConfig", mapper.readTree("{}"));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::Lambda::Version", "MyFuncVersion"), props, ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(lambda, never()).publishVersionOrLast(any(), any(), any(), any());
    }

    @Test
    void aRefusedAllocationDeletesTheVersionThisRunPublishedAndKeepsTheRefusal() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(published());
        AwsException refusal = new AwsException("InvalidParameterValueException", "capacity", 400);
        doThrow(refusal).when(concurrency).put(any(), any(), any(), anyInt(), anyString());
        doThrow(new AwsException("ServiceException", "cleanup failed", 500))
                .when(lambda).deleteFunction("us-east-1", "my-fn", "3");

        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::Lambda::Version", "MyFuncVersion"), versionProperties(), ctx()));

        assertSame(refusal, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        InOrder order = inOrder(concurrency, lambda);
        order.verify(concurrency).delete("us-east-1", "my-fn", "3", "000000000000");
        order.verify(lambda).deleteFunction("us-east-1", "my-fn", "3");
    }

    @Test
    void aRefusedAllocationLeavesAVersionThatAlreadyExisted() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(found());
        when(concurrency.get("us-east-1", "my-fn", "3", "000000000000")).thenReturn(oneEnvironment());
        doThrow(new AwsException("InvalidParameterValueException", "capacity", 400))
                .when(concurrency).put(any(), any(), any(), anyInt(), anyString());

        assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::Lambda::Version", "MyFuncVersion"), versionProperties(), ctx()));

        verify(lambda, never()).deleteFunction(any(), any(), any());
        verify(concurrency, never()).delete(any(), any(), any(), any());
    }

    @Test
    void aStackThatKeepsItsFailedResourcesKeepsTheVersionWhoseAllocationFailed() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(published());
        when(concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000"))
                .thenReturn(capacity("FAILED", 0, "runtime initialization failed"));
        ProvisionContext retained = ctx();
        when(retained.engine().retainFailedResources()).thenReturn(true);
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, versionProperties(), retained));

        assertTrue(failure.getMessage().contains("Provisioned concurrency for version 3 did not become READY"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:function:my-fn:3", r.getPhysicalId());
        verify(lambda, never()).deleteFunction(any(), any(), any());
    }

    @Test
    void aVersionWithoutSettingsIsPublishedAlone() {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(published());
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");

        provisioner.provision(resource("AWS::Lambda::Version", "MyFuncVersion"), props, ctx());

        verify(lambda, never()).putRuntimeManagementConfig(any(), any(), any(), any(), any());
        verifyNoInteractions(concurrency);
    }

    @Test
    void theRollbackOfACreateGivesAVersionThatWasThereItsProvisionedConcurrencyBack() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(found());
        when(concurrency.get("us-east-1", "my-fn", "3", "000000000000")).thenReturn(oneEnvironment());
        when(concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000")).thenReturn(capacity("READY", 2, null));
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        provisioner.provision(r, versionProperties(), ctx());

        assertTrue(provisioner.undoTakeover(r, "us-east-1"));

        InOrder order = inOrder(concurrency);
        order.verify(concurrency).put("us-east-1", "my-fn", "3", 2, "000000000000");
        order.verify(concurrency).put("us-east-1", "my-fn", "3", 1, "000000000000");
        verify(lambda, never()).deleteFunction(any(), any(), any());
    }

    @Test
    void theRollbackOfACreateTakesProvisionedConcurrencyOffAVersionThatHadNone() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(found());
        when(concurrency.get("us-east-1", "my-fn", "3", "000000000000")).thenThrow(
                new AwsException("ProvisionedConcurrencyConfigNotFoundException", "none", 404));
        when(concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000")).thenReturn(capacity("READY", 2, null));
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        provisioner.provision(r, versionProperties(), ctx());

        assertTrue(provisioner.undoTakeover(r, "us-east-1"));

        verify(concurrency).delete("us-east-1", "my-fn", "3", "000000000000");
    }

    /** Settings that cannot be read end the create before they are changed, and the version stays marked as found. */
    @Test
    void aVersionThatWasThereStaysWhenItsSettingsCannotBeRead() throws Exception {
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(found());
        when(concurrency.get("us-east-1", "my-fn", "3", "000000000000")).thenThrow(
                new AwsException("ServiceException", "simulated", 500));
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");

        assertThrows(AwsException.class, () -> provisioner.provision(r, versionProperties(), ctx()));

        assertTrue(provisioner.undoTakeover(r, "us-east-1"));
        verify(concurrency, never()).put(any(), any(), any(), anyInt(), any());
        verify(concurrency, never()).delete(any(), any(), any(), any());
    }

    @Test
    void theRollbackOfAReplacementGivesTheVersionItFoundItsSettingsBack() throws Exception {
        String former = "arn:aws:lambda:us-east-1:000000000000:function:old-fn";
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        r.setPhysicalId(former + ":1");
        moveToAVersionThatWasThere(r, former);

        assertTrue(provisioner.rollbackUpdate(r, event -> { }));

        verify(concurrency).put("us-east-1", "my-fn", "3", 1, "000000000000");
        verify(lambda, never()).deleteFunction(any(), any(), any());
        assertEquals(former + ":1", r.getPhysicalId());
        assertFalse(provisioner.undoTakeover(r, "us-east-1"), "the stack published the version it has again");
    }

    /** The version the stack goes back to is one it found, and the delete of the new one takes a second attempt. */
    @Test
    void aRetriedRollbackLeavesTheFormerVersionItsSettings() throws Exception {
        String former = publishedVersion().getFunctionArn();
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(found());
        when(concurrency.get("us-east-1", "my-fn", "3", "000000000000")).thenReturn(oneEnvironment());
        when(concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000")).thenReturn(capacity("READY", 2, null));
        provisioner.provision(r, versionProperties(), ctx());
        LambdaFunction next = versionNumbered("1");
        next.setFunctionName("next-fn");
        next.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:next-fn:1");
        LambdaFunction function = new LambdaFunction();
        function.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:next-fn");
        when(lambda.getFunction("us-east-1", "next-fn")).thenReturn(function);
        when(lambda.publishVersionOrLast(any(), any(), any(), any()))
                .thenReturn(new LambdaService.PublishedVersion(next, true));
        provisioner.provision(r, mapper.readTree("{\"FunctionName\": \"next-fn\"}"), ProvisionContexts.update(
                "us-east-1", "000000000000", "my-stack", former, versionProperties().toString()));
        when(lambda.deleteFunction("us-east-1", next.getFunctionArn(), "1"))
                .thenThrow(new AwsException("ServiceException", "simulated", 500)).thenReturn(true);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r, event -> { }));
        assertTrue(provisioner.rollbackUpdate(r, event -> { }));

        assertEquals(former, r.getPhysicalId());
        verify(concurrency, never()).put("us-east-1", "my-fn", "3", 1, "000000000000");
        assertTrue(provisioner.undoTakeover(r, "us-east-1"), "the stack found the version it has again");
    }

    @Test
    void anUpdateWhoseSettingsAreRefusedGivesTheVersionItFoundItsSettingsBack() throws Exception {
        String former = "arn:aws:lambda:us-east-1:000000000000:function:old-fn";
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        r.setPhysicalId(former + ":1");
        when(concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000"))
                .thenReturn(capacity("FAILED", 0, "runtime initialization failed"));

        assertThrows(AwsException.class, () -> moveToAVersionThatWasThere(r, former));

        verify(concurrency).put("us-east-1", "my-fn", "3", 1, "000000000000");
        verify(lambda, never()).deleteFunction(any(), any(), any());
    }

    private void moveToAVersionThatWasThere(StackResource r, String former) throws Exception {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:my-fn");
        when(lambda.getFunction("us-east-1", "my-fn")).thenReturn(function);
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(found());
        when(concurrency.get("us-east-1", "my-fn", "3", "000000000000")).thenReturn(oneEnvironment());
        if (concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000") == null) {
            when(concurrency.put("us-east-1", "my-fn", "3", 2, "000000000000")).thenReturn(capacity("READY", 2, null));
        }
        provisioner.provision(r, versionProperties(), ProvisionContexts.update("us-east-1", "000000000000", "my-stack",
                former + ":1", "{\"FunctionName\": \"old-fn\"}"));
    }

    /** What a rollback could not delete is left to the next update that commits, not to the rollback of a later one. */
    @Test
    void aLaterFailedUpdateDoesNotRetryTheDeleteAnEarlierRollbackLeft() throws Exception {
        String former = "arn:aws:lambda:us-east-1:000000000000:function:old-fn";
        String kept = "{\"FunctionName\": \"old-fn\"}";
        StackResource r = resource("AWS::Lambda::Version", "MyFuncVersion");
        r.setPhysicalId(former + ":1");
        for (String name : List.of("old-fn", "my-fn")) {
            LambdaFunction function = new LambdaFunction();
            function.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:" + name);
            when(lambda.getFunction("us-east-1", name)).thenReturn(function);
        }
        when(lambda.listVersionsByFunction("us-east-1", "old-fn")).thenReturn(List.of(versionNumbered("1")));
        when(lambda.publishVersionOrLast(any(), any(), any(), any())).thenReturn(published());
        provisioner.provision(r, mapper.readTree("{\"FunctionName\": \"my-fn\"}"),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", former + ":1", kept));
        String replacement = publishedVersion().getFunctionArn();
        doThrow(new AwsException("ServiceException", "simulated", 500))
                .when(lambda).deleteFunction("us-east-1", replacement, "3");
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r, event -> { }));

        provisioner.provision(r, mapper.readTree(kept),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", former + ":1", kept));

        assertTrue(provisioner.rollbackUpdate(r, event -> { }));
        assertEquals(former + ":1", r.getPhysicalId());
        verify(lambda, times(1)).deleteFunction(any(), any(), any());
    }

    @Test
    void aliasSetsPhysicalIdFromAliasArn() {
        when(lambda.createAlias(eq("us-east-1"), eq("my-fn"), eq("production"), eq("3"), isNull(), isNull()))
                .thenReturn(alias("3"));

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.put("Name", "production");
        props.put("FunctionVersion", "3");
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        provisioner.provision(r, props, ctx());

        assertEquals(ALIAS_ARN, r.getPhysicalId());
        assertEquals(ALIAS_ARN, r.getAttributes().get("AliasArn"));
    }

    private ObjectNode updatePolicy(String group) {
        ObjectNode policy = mapper.createObjectNode();
        policy.putObject("CodeDeployLambdaAliasUpdate")
                .put("ApplicationName", "application").put("DeploymentGroupName", group);
        return policy;
    }

    private ProvisionContext updateContext(JsonNode policy, JsonNode priorPolicy) {
        return updateContext(ALIAS_ARN, policy, priorPolicy);
    }

    private ProvisionContext updateContext(String aliasArn, JsonNode policy, JsonNode priorPolicy) {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(), create.stackName(),
                aliasArn, event -> {}, mapper.createObjectNode(), policy, priorPolicy);
    }

    private ObjectNode aliasProperties() {
        return mapper.createObjectNode().put("FunctionName", "my-fn").put("Name", "production")
                .put("FunctionVersion", "3").put("Description", "changed");
    }

    @Test
    void rollbackRestoresTheActualAliasAndCapacityUsingThePriorDeploymentPolicy() {
        LambdaAlias prior = alias("2");
        prior.setDescription("previous");
        prior.setRoutingConfig(Map.of("1", 0.25));
        LambdaAlias updated = alias("3");
        doReturn(prior, updated).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(updated);
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenReturn(capacity("READY", 2, null));
        when(concurrency.put("us-east-1", "my-fn", "production", 2, "000000000000"))
                .thenReturn(capacity("READY", 2, null));
        JsonNode policy = updatePolicy("new-group");
        JsonNode priorPolicy = updatePolicy("previous-group");
        StackResource resource = resource("AWS::Lambda::Alias", "Alias");
        resource.setPhysicalId(ALIAS_ARN);

        provisioner.provision(resource, aliasProperties(), updateContext(policy, priorPolicy));
        assertTrue(provisioner.rollbackUpdate(resource, event -> {}));

        InOrder order = inOrder(deployments, lambda, concurrency);
        order.verify(deployments).shift(eq(resource), eq("us-east-1"), eq(prior), eq("3"),
                eq(policy.get("CodeDeployLambdaAliasUpdate")), any());
        order.verify(lambda).updateAlias("us-east-1", "my-fn", "production", "3", "changed", Map.of());
        order.verify(deployments).stopBeforeRestore(eq(resource), eq("us-east-1"), any());
        order.verify(deployments).shift(eq(resource), eq("us-east-1"), eq(updated), eq("2"),
                eq(priorPolicy.get("CodeDeployLambdaAliasUpdate")), any());
        order.verify(lambda).restoreAlias("us-east-1", "my-fn", "production", "2", "previous", Map.of("1", 0.25));
        order.verify(concurrency).put("us-east-1", "my-fn", "production", 2, "000000000000");
        verify(lambda, never()).createAlias(any(), any(), any(), any(), any(), any());
    }

    @Test
    void anotherAccountsAliasThatWentBackIsReadyWhenTheRollbackEnds() {
        when(concurrency.get("us-east-1", OTHERS_FUNCTION, "production", "000000000000"))
                .thenReturn(capacity("READY", 2, null), capacity("IN_PROGRESS", 0, null), capacity("READY", 2, null));

        rollBackAnotherAccountsAlias(othersAlias("3"));

        verify(lambda).restoreAlias("us-east-1", OTHERS_FUNCTION, "production", "2", null, Map.of());
        verify(concurrency, times(3)).get("us-east-1", OTHERS_FUNCTION, "production", "000000000000");
        verify(concurrency, never()).put(any(), any(), any(), anyInt(), any());
    }

    @Test
    void anotherAccountsAliasThatNeverMovedIsNotWaitedFor() {
        when(concurrency.get("us-east-1", OTHERS_FUNCTION, "production", "000000000000"))
                .thenReturn(capacity("READY", 2, null), capacity("IN_PROGRESS", 1, null));

        rollBackAnotherAccountsAlias(othersAlias("2"));

        verify(lambda, never()).restoreAlias(any(), any(), any(), any(), any(), any());
        verify(concurrency, times(2)).get("us-east-1", OTHERS_FUNCTION, "production", "000000000000");
        verify(concurrency, never()).put(any(), any(), any(), anyInt(), any());
    }

    /** Fails an update of the alias at version 2, which leaves it as {@code left}, and rolls it back. */
    private void rollBackAnotherAccountsAlias(LambdaAlias left) {
        when(lambda.inNamedAccount(any(), any(), any()))
                .thenAnswer(call -> call.<Supplier<Object>>getArgument(2).get());
        doReturn(othersAlias("2"), left).when(lambda).getAlias("us-east-1", OTHERS_FUNCTION, "production");
        AwsException refused = new AwsException("AccessDeniedException", "not authorized", 403);
        when(lambda.updateAlias(any(), any(), any(), eq("3"), any(), any())).thenThrow(refused);
        StackResource resource = resource("AWS::Lambda::Alias", "Alias");
        resource.setPhysicalId(OTHERS_FUNCTION + ":production");

        assertSame(refused, assertThrows(AwsException.class, () -> timed.provision(resource,
                aliasProperties().put("FunctionName", OTHERS_FUNCTION),
                updateContext(OTHERS_FUNCTION + ":production", null, null))));

        assertEquals(0, refused.getSuppressed().length);
        assertFalse(resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    private LambdaAlias othersAlias(String functionVersion) {
        LambdaAlias alias = alias(functionVersion);
        alias.setAliasArn(OTHERS_FUNCTION + ":production");
        return alias;
    }

    @Test
    void failedRestorationRetainsTheDeploymentAndSnapshotForRollbackRetry() {
        LambdaAlias prior = alias("2");
        doReturn(prior, alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        noProvisionedConcurrency();
        JsonNode policy = updatePolicy("new-group");
        JsonNode priorPolicy = updatePolicy("previous-group");
        IllegalStateException failure = new IllegalStateException("post-traffic hook failed");
        doAnswer(invocation -> {
            StackResource resource = invocation.getArgument(0);
            resource.getAttributes().put(LambdaAliasDeployment.DEPLOYMENT_ATTR, "forward-deployment");
            throw failure;
        }).when(deployments).shift(any(), any(), any(), eq("3"), any(), any());
        doThrow(new IllegalStateException("deployment has not stopped")).doNothing()
                .when(deployments).stopBeforeRestore(any(), any(), any());
        StackResource attempted = resource("AWS::Lambda::Alias", "Alias");
        attempted.setPhysicalId(ALIAS_ARN);

        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                provisioner.provision(attempted, aliasProperties(), updateContext(policy, priorPolicy))));
        assertEquals(1, failure.getSuppressed().length);
        assertTrue(attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        verify(lambda, never()).updateAlias(any(), any(), any(), any(), any(), any());
        verify(lambda, never()).restoreAlias(any(), any(), any(), any(), any(), any());

        StackResource restored = resource("AWS::Lambda::Alias", "Alias");
        restored.setPhysicalId(ALIAS_ARN);
        provisioner.mergeFailedUpdateResourceTracking(restored, attempted);
        assertEquals("forward-deployment", restored.getAttributes().get(LambdaAliasDeployment.DEPLOYMENT_ATTR));
        LambdaVersionAliasCfnProvisioner retry =
                new LambdaVersionAliasCfnProvisioner(lambda, functions, concurrency, deployments);
        assertTrue(retry.rollbackUpdate(restored, event -> {}));
        verify(deployments).shift(eq(restored), eq("us-east-1"), any(), eq("2"),
                eq(priorPolicy.get("CodeDeployLambdaAliasUpdate")), any());
        verify(lambda).restoreAlias("us-east-1", "my-fn", "production", "2", null, Map.of());
        verify(concurrency).delete("us-east-1", "my-fn", "production", "000000000000");
        assertFalse(restored.getAttributes().containsKey(LambdaAliasDeployment.DEPLOYMENT_ATTR));
    }

    private void noProvisionedConcurrency() {
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenThrow(new AwsException("ProvisionedConcurrencyConfigNotFoundException",
                        "No Provisioned Concurrency Config found for this function", 404));
    }

    @Test
    void aliasWithoutProvisionedConcurrencyCanUpdateAndRollBack() {
        noProvisionedConcurrency();
        doReturn(alias("2"), alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        StackResource resource = resource("AWS::Lambda::Alias", "Alias");
        resource.setPhysicalId(ALIAS_ARN);
        provisioner.provision(resource, aliasProperties(), updateContext(null, null));
        assertTrue(provisioner.rollbackUpdate(resource, event -> {}));
        verify(lambda).updateAlias("us-east-1", "my-fn", "production", "3", "changed", Map.of());
        verify(lambda).restoreAlias("us-east-1", "my-fn", "production", "2", null, Map.of());
        verify(concurrency).delete("us-east-1", "my-fn", "production", "000000000000");
    }

    @Test
    void initialCreationWithAnUpdatePolicyDoesNotRunCodeDeploy() {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        ProvisionContext create = ctx();
        ProvisionContext context = new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), null, event -> {}, null, updatePolicy("group"), null);
        provisioner.provision(resource("AWS::Lambda::Alias", "Alias"), aliasProperties(), context);
        verifyNoInteractions(deployments);
    }

    @Test
    void invalidProvisionedConcurrencyFailsBeforeCreatingTheAlias() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        JsonNode props = mapper.readTree("""
            {"FunctionName":"my-fn","Name":"production","FunctionVersion":"3",
             "ProvisionedConcurrencyConfig":{"ProvisionedConcurrentExecutions":"invalid"}}
            """);
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        verifyNoInteractions(lambda);
    }

    private JsonNode provisionedProperties() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        return mapper.readTree("""
            {"FunctionName":"my-fn","Name":"production","FunctionVersion":"3",
             "ProvisionedConcurrencyConfig":{"ProvisionedConcurrentExecutions":2}}
            """);
    }

    /** What the version that was there has: one environment. */
    private static ProvisionedConcurrencyPool.Status oneEnvironment() {
        return new ProvisionedConcurrencyPool.Status(1, 1, 1, "READY", null, "2026-01-01T00:00:00Z");
    }

    private ProvisionedConcurrencyPool.Status capacity(String state, int allocated, String reason) {
        return new ProvisionedConcurrencyPool.Status(2, allocated, allocated, state, reason, "2026-01-01T00:00:00Z");
    }

    @Test
    void aliasWaitsForTheDeclaredCapacityToInitialize() throws Exception {
        JsonNode props = provisionedProperties();
        when(concurrency.put("us-east-1", "my-fn", "production", 2, "000000000000"))
                .thenReturn(capacity("IN_PROGRESS", 0, null));
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenReturn(capacity("READY", 2, null));
        StackResource r = resource("AWS::Lambda::Alias", "Alias");
        timed.provision(r, props, ctx());
        verify(concurrency).get("us-east-1", "my-fn", "production", "000000000000");
        assertEquals(TestTime.DEFAULT_START.plusMillis(200), time.now(), "one 200 ms poll");
        assertEquals(ALIAS_ARN, r.getPhysicalId());
    }

    @Test
    void aliasInitializationFailureDoesNotReportSuccessfulProvisioning() throws Exception {
        JsonNode props = provisionedProperties();
        when(concurrency.put("us-east-1", "my-fn", "production", 2, "000000000000"))
                .thenReturn(capacity("FAILED", 0, "runtime initialization failed"));
        StackResource r = resource("AWS::Lambda::Alias", "Alias");
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("InternalFailure", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("runtime initialization failed"));
        assertEquals(ALIAS_ARN, r.getPhysicalId(), "Failed initialization retains the alias identity for cleanup");
    }

    @Test
    void aliasInitializationFailsAfterFiveMinutesWithoutReadyCapacity() throws Exception {
        JsonNode props = provisionedProperties();
        capacityBecomesReadyAt(null);
        AwsException failure = assertThrows(AwsException.class,
                () -> timed.provision(resource("AWS::Lambda::Alias", "Alias"), props, ctx()));
        assertEquals("InternalFailure", failure.getErrorCode());
        assertEquals("Provisioned concurrency for alias production did not become READY (status IN_PROGRESS): "
                + "initialization deadline exceeded", failure.getMessage());
        assertEquals(TestTime.DEFAULT_START.plus(Duration.ofMinutes(5)), time.now());
        verify(concurrency, Mockito.times(1500)).get("us-east-1", "my-fn", "production", "000000000000");
    }

    @Test
    void capacityThatBecomesReadyAtTheFiveMinuteDeadlineStillCompletesTheAlias() throws Exception {
        JsonNode props = provisionedProperties();
        capacityBecomesReadyAt(TestTime.DEFAULT_START.plus(Duration.ofMinutes(5)));
        StackResource r = resource("AWS::Lambda::Alias", "Alias");
        timed.provision(r, props, ctx());
        assertEquals(TestTime.DEFAULT_START.plus(Duration.ofMinutes(5)), time.now());
        assertEquals(ALIAS_ARN, r.getPhysicalId());
    }

    @Test
    void capacityThatBecomesReadyJustAfterTheDeadlineIsNotWaitedFor() throws Exception {
        JsonNode props = provisionedProperties();
        capacityBecomesReadyAt(TestTime.DEFAULT_START.plus(Duration.ofMinutes(5)).plusNanos(1));
        AwsException failure = assertThrows(AwsException.class,
                () -> timed.provision(resource("AWS::Lambda::Alias", "Alias"), props, ctx()));
        assertTrue(failure.getMessage().contains("initialization deadline exceeded"), failure.getMessage());
        assertEquals(TestTime.DEFAULT_START.plus(Duration.ofMinutes(5)), time.now());
    }

    /** The capacity reads as IN_PROGRESS until the timeline reaches {@code instant}; always, when null. */
    private void capacityBecomesReadyAt(Instant instant) {
        when(concurrency.put("us-east-1", "my-fn", "production", 2, "000000000000"))
                .thenReturn(capacity("IN_PROGRESS", 0, null));
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000")).thenAnswer(call ->
                instant == null || time.now().isBefore(instant)
                        ? capacity("IN_PROGRESS", 0, null) : capacity("READY", 2, null));
    }

    @Test
    void interruptedInitializationPreservesTheInterruptAndFailsProvisioning() throws Exception {
        JsonNode props = provisionedProperties();
        when(concurrency.put("us-east-1", "my-fn", "production", 2, "000000000000"))
                .thenReturn(capacity("IN_PROGRESS", 0, null));
        boolean preserved;
        Thread.currentThread().interrupt();
        try {
            AwsException failure = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource("AWS::Lambda::Alias", "Alias"), props, ctx()));
            assertTrue(failure.getMessage().contains("Interrupted"));
        } finally {
            preserved = Thread.interrupted();
        }
        assertTrue(preserved);
    }

    @Test
    void removingTheDeclaredPropertyDeletesItsAllocation() throws Exception {
        JsonNode prior = provisionedProperties();
        ObjectNode next = (ObjectNode) prior.deepCopy();
        next.remove("ProvisionedConcurrencyConfig");
        ProvisionContext create = ctx();
        ProvisionContext update = new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), ALIAS_ARN, event -> {}, prior);
        doReturn(alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenReturn(capacity("READY", 2, null));
        when(lambda.updateAlias(eq("us-east-1"), eq("my-fn"), eq("production"), eq("3"), isNull(), eq(Map.of())))
                .thenReturn(alias("3"));
        provisioner.provision(resource("AWS::Lambda::Alias", "Alias"), next, update);
        verify(concurrency).delete("us-east-1", "my-fn", "production", "000000000000");
    }

    @Test
    void anUndeclaredPropertyDoesNotDeleteAnExternalAllocation() throws Exception {
        ObjectNode props = (ObjectNode) provisionedProperties().deepCopy();
        props.remove("ProvisionedConcurrencyConfig");
        provisioner.provision(resource("AWS::Lambda::Alias", "Alias"), props, ctx());
        verifyNoInteractions(concurrency);
    }

    @Test
    void anAliasThatIsThereAlreadyIsNotTakenOver() throws Exception {
        AwsException taken = new AwsException("ResourceConflictException", "Alias already exists: production", 409);
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenThrow(taken);
        StackResource created = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        assertSame(taken, assertThrows(AwsException.class,
                () -> provisioner.provision(created, mapper.readTree(WITH_PROVISIONED), ctx())));

        assertNull(created.getPhysicalId());

        String staging = ALIAS_ARN.replace(":production", ":staging");
        StackResource renamed = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        renamed.setPhysicalId(staging);
        ProvisionContext rename = ProvisionContexts.update("us-east-1", "000000000000", "my-stack", staging,
                WITH_PROVISIONED.replace("\"production\"", "\"staging\""));

        assertSame(taken, assertThrows(AwsException.class,
                () -> provisioner.provision(renamed, mapper.readTree(WITHOUT_PROVISIONED), rename)));

        assertEquals(staging, renamed.getPhysicalId());
        // Taken over, the alias would move to the template's version at once and go when the stack goes.
        verify(lambda, never()).updateAlias(any(), any(), any(), any(), any(), any());
        verify(lambda, never()).deleteAlias(any(), any(), any());
        verifyNoInteractions(concurrency);
    }

    @Test
    void aFunctionThatIsMissingFailsTheAlias() {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("ResourceNotFoundException", "Function not found: my-fn", 404));

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-fn");
        props.put("Name", "production");
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void deleteAliasParsesFunctionAndAliasFromArn() {
        provisioner.delete("AWS::Lambda::Alias", ALIAS_ARN, "us-east-1");
        verify(lambda).deleteAlias("us-east-1", "my-fn", "production");
    }

    /** A function name has at most 64 characters and an alias 128; a FunctionName may have 140 in all. */
    @Test
    void deleteTakesTheLongestAliasArn() {
        String function = "f".repeat(64);
        String alias = "a".repeat(128);
        provisioner.delete("AWS::Lambda::Alias",
                "arn:aws:lambda:us-east-1:000000000000:function:" + function + ":" + alias, "us-east-1");
        verify(lambda).deleteAlias("us-east-1", function, alias);
    }

    @Test
    void deleteAliasAlreadyGoneIsIdempotent() {
        // The function may have been deleted first, taking its aliases with it; a stack delete has
        // to stay idempotent rather than transition to DELETE_FAILED.
        Mockito.doThrow(new AwsException("ResourceNotFoundException", "Alias not found: production", 404))
                .when(lambda).deleteAlias(any(), any(), any());

        provisioner.delete("AWS::Lambda::Alias", ALIAS_ARN, "us-east-1");
    }

    @Test
    void deleteVersionUsesTheQualifiedNativeDelete() {
        String physical = "arn:aws:lambda:us-east-1:000000000000:function:my-fn:3";

        provisioner.delete("AWS::Lambda::Version", physical, "us-east-1");

        verify(lambda).deleteFunction("us-east-1", physical, "3");
    }

    @Test
    void deleteVersionWhoseParentIsAlreadyAbsentIsIdempotent() {
        String physical = "arn:aws:lambda:us-east-1:000000000000:function:my-fn:3";
        Mockito.doThrow(new AwsException("ResourceNotFoundException", "Function not found", 404))
                .when(lambda).deleteFunction("us-east-1", physical, "3");

        provisioner.delete("AWS::Lambda::Version", physical, "us-east-1");

        verify(lambda).deleteFunction("us-east-1", physical, "3");
    }

    @Test
    void deleteVersionPropagatesAliasConflictAndOtherFailures() {
        String physical = "arn:aws:lambda:us-east-1:000000000000:function:my-fn:3";
        for (AwsException expected : new AwsException[] {
                new AwsException("ResourceConflictException", "Alias references version", 409),
                new AwsException("AccessDeniedException", "Denied", 403),
                new AwsException("UnexpectedNotFound", "Unexpected missing response", 404)}) {
            Mockito.doThrow(expected).when(lambda).deleteFunction("us-east-1", physical, "3");

            assertEquals(expected, assertThrows(AwsException.class, () ->
                    provisioner.delete("AWS::Lambda::Version", physical, "us-east-1")));
        }
    }

    @Test
    void deleteVersionNeverTurnsAnUnqualifiedOrAliasIdentityIntoAFunctionDelete() {
        for (String physical : new String[] {
                "LegacyVersion-1a2b3c4d",
                "arn:aws:lambda:us-east-1:000000000000:function:my-fn",
                "arn:aws:lambda:us-east-1:000000000000:function:my-fn:$LATEST",
                "arn:aws:lambda:us-east-1:000000000000:function:my-fn:production"}) {
            provisioner.delete("AWS::Lambda::Version", physical, "us-east-1");
        }
        verifyNoInteractions(lambda);
    }

    @Test
    void deleteVersionRejectsAnEmptyQualifierBeforeNativeDeletion() {
        AwsException failure = assertThrows(AwsException.class, () ->
                provisioner.delete("AWS::Lambda::Version",
                        "arn:aws:lambda:us-east-1:000000000000:function:my-fn:", "us-east-1"));

        assertEquals("InvalidParameterValueException", failure.getErrorCode());
        assertEquals("Qualifier segment is empty", failure.getMessage());
        verifyNoInteractions(lambda);
    }

    @Test
    void deleteVersionRejectsAnArnFromAnotherRegionBeforeNativeDeletion() {
        AwsException failure = assertThrows(AwsException.class, () ->
                provisioner.delete("AWS::Lambda::Version",
                        "arn:aws:lambda:us-west-2:000000000000:function:my-fn:3", "us-east-1"));

        assertEquals("InvalidParameterValueException", failure.getErrorCode());
        verifyNoInteractions(lambda);
    }

    @Test
    void deleteToleratesAPhysicalIdThatIsNotAnAliasArn() {
        // Stacks created before this provisioner existed got the generic fallback's physical id
        // (logicalId + "-" + short uuid) for an explicitly declared Lambda::Alias. Deleting such a
        // stack after upgrading must not fail on an unparseable id.
        provisioner.delete("AWS::Lambda::Alias", "MyFuncAliasproduction-1a2b3c4d", "us-east-1");
        verifyNoInteractions(lambda);
    }

    // --- dropped Description, against a real in-memory LambdaService ---

    private static final String WITH_DESCRIPTION = """
            {"FunctionName":"my-fn","Name":"production","FunctionVersion":"1","Description":"orig",
             "RoutingConfig":{"AdditionalVersionWeights":[{"FunctionVersion":"2","FunctionWeight":0.1}]}}
            """;
    private static final String WITHOUT_DESCRIPTION = """
            {"FunctionName":"my-fn","Name":"production","FunctionVersion":"1",
             "RoutingConfig":{"AdditionalVersionWeights":[{"FunctionVersion":"2","FunctionWeight":0.1}]}}
            """;

    private LambdaService realLambda() {
        when(concurrency.get(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new AwsException("ProvisionedConcurrencyConfigNotFoundException", "absent", 404));
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        LambdaFunctionStore functionStore = new LambdaFunctionStore(storageFactory);
        LambdaAliasStore aliasStore = new LambdaAliasStore(storageFactory);
        LambdaService real = new LambdaService(functionStore, null, mock(LambdaConcurrencyLimiter.class),
                mock(WarmPool.class), new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(),
                null, new RegionResolver("us-east-1", "000000000000"), null, aliasStore,
                new LambdaTargetResolver(functionStore, aliasStore), null, null, null, null, null,
                storageFactory, null, null, null, null, JacksonConfig.jsonMapper(), null);
        real.createFunction("us-east-1", new HashMap<>(Map.of("FunctionName", "my-fn", "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role", "Handler", "index.handler",
                "Timeout", 10, "MemorySize", 256)));
        for (int version = 1; version <= 3; version++) {
            real.updateFunctionConfiguration("us-east-1", "my-fn", Map.of("Timeout", 10 + version));
            real.publishVersion("us-east-1", "my-fn", null);
        }
        return real;
    }

    private StackResource deployAlias(LambdaService real, String properties) throws Exception {
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        new LambdaVersionAliasCfnProvisioner(real, uncheckedFunctions(real), concurrency, deployments)
                .provision(r, mapper.readTree(properties), ctx());
        return r;
    }

    private void updateAlias(LambdaService real, StackResource r, String previous, String current) throws Exception {
        new LambdaVersionAliasCfnProvisioner(real, uncheckedFunctions(real), concurrency, deployments)
                .provision(r, mapper.readTree(current),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack",
                        r.getPhysicalId(), previous));
    }

    @Test
    void aliasDescriptionDroppedFromTheTemplateIsClearedOnUpdate() throws Exception {
        LambdaService real = realLambda();
        StackResource r = deployAlias(real, WITH_DESCRIPTION);
        assertEquals("orig", real.getAlias("us-east-1", "my-fn", "production").getDescription());

        updateAlias(real, r, WITH_DESCRIPTION, WITHOUT_DESCRIPTION);

        assertNull(real.getAlias("us-east-1", "my-fn", "production").getDescription());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aliasDescriptionThatTheUpdateAddedIsGoneAfterItsRollback(boolean empty) throws Exception {
        LambdaService real = realLambda();
        StackResource r = deployAlias(real, WITHOUT_DESCRIPTION);
        if (empty) {
            real.updateAlias("us-east-1", "my-fn", "production", null, "", null);
        }

        updateAlias(real, r, WITHOUT_DESCRIPTION, WITH_DESCRIPTION);
        assertEquals("orig", real.getAlias("us-east-1", "my-fn", "production").getDescription());
        assertTrue(new LambdaVersionAliasCfnProvisioner(real, uncheckedFunctions(real), concurrency, deployments)
                .rollbackUpdate(r, event -> {}));

        assertEquals(empty ? "" : null, real.getAlias("us-east-1", "my-fn", "production").getDescription());
    }

    @Test
    void changedAliasDescriptionStillApplies() throws Exception {
        LambdaService real = realLambda();
        StackResource r = deployAlias(real, WITH_DESCRIPTION);

        updateAlias(real, r, WITH_DESCRIPTION, WITH_DESCRIPTION.replace("orig", "changed"));

        assertEquals("changed", real.getAlias("us-east-1", "my-fn", "production").getDescription());
    }

    @Test
    void emptyAliasDescriptionIsStoredAsGivenAndALaterDropClearsIt() throws Exception {
        LambdaService real = realLambda();
        StackResource r = deployAlias(real, WITH_DESCRIPTION);
        String empty = WITH_DESCRIPTION.replace("\"orig\"", "\"\"");

        updateAlias(real, r, WITH_DESCRIPTION, empty);
        assertEquals("", real.getAlias("us-east-1", "my-fn", "production").getDescription());

        updateAlias(real, r, empty, WITHOUT_DESCRIPTION);
        assertNull(real.getAlias("us-east-1", "my-fn", "production").getDescription());
    }

    @Test
    void aliasDescriptionSetOutsideTheStackSurvivesAnUpdateThatNeverDeclaredIt() throws Exception {
        LambdaService real = realLambda();
        StackResource r = deployAlias(real, WITHOUT_DESCRIPTION);
        real.updateAlias("us-east-1", "my-fn", "production", null, "outside", null);

        updateAlias(real, r, WITHOUT_DESCRIPTION, WITHOUT_DESCRIPTION.replace("\"1\"", "\"3\""));

        LambdaAlias stored = real.getAlias("us-east-1", "my-fn", "production");
        assertEquals("outside", stored.getDescription());
        assertEquals("3", stored.getFunctionVersion());
    }

    @Test
    void aliasDescriptionDroppedThenSetOutsideTheStackSurvivesALaterUpdateThatStillDoesNotDeclareIt()
            throws Exception {
        LambdaService real = realLambda();
        StackResource r = deployAlias(real, WITH_DESCRIPTION);
        updateAlias(real, r, WITH_DESCRIPTION, WITHOUT_DESCRIPTION);
        real.updateAlias("us-east-1", "my-fn", "production", null, "outside", null);

        updateAlias(real, r, WITHOUT_DESCRIPTION, WITHOUT_DESCRIPTION.replace("\"1\"", "\"3\""));

        LambdaAlias stored = real.getAlias("us-east-1", "my-fn", "production");
        assertEquals("outside", stored.getDescription());
        assertEquals("3", stored.getFunctionVersion());
    }

    @Test
    void droppingTheAliasDescriptionKeepsTheVersionAndTheRoutingConfig() throws Exception {
        LambdaService real = realLambda();
        StackResource r = deployAlias(real, WITH_DESCRIPTION);

        updateAlias(real, r, WITH_DESCRIPTION, WITHOUT_DESCRIPTION);

        LambdaAlias stored = real.getAlias("us-east-1", "my-fn", "production");
        assertEquals("1", stored.getFunctionVersion());
        assertEquals(Map.of("2", 0.1), stored.getRoutingConfig());
    }

    @Test
    void anAliasOnAVersionThatIsNotThereIsRefusedButKeptAndPutBack() throws Exception {
        String missing = "Function not found: arn:aws:lambda:us-east-1:000000000000:function:my-fn:9";
        String nowhere = WITHOUT_DESCRIPTION.replace("\"1\"", "\"9\"");
        LambdaService real = realLambda();
        AwsRefusals.assertRefused("ResourceNotFoundException", 404, missing, () -> deployAlias(real, nowhere));
        assertEquals(List.of(), real.listAliases("us-east-1", "my-fn"));

        StackResource r = deployAlias(real, WITHOUT_DESCRIPTION);
        AwsRefusals.assertRefused("ResourceNotFoundException", 404, missing,
                () -> updateAlias(real, r, WITHOUT_DESCRIPTION, nowhere));
        assertEquals("1", real.getAlias("us-east-1", "my-fn", "production").getFunctionVersion());

        // What an earlier version took: a later update names it again, and a stack goes back to it either way.
        real.restoreAlias("us-east-1", "my-fn", "production", "9", null, null);
        updateAlias(real, r, nowhere, nowhere.replace("\"FunctionVersion\":\"9\"",
                "\"FunctionVersion\":\"9\",\"Description\":\"kept\""));
        assertEquals("kept", real.getAlias("us-east-1", "my-fn", "production").getDescription());
        // Its weights are new, so the versions they join are asked for.
        AwsRefusals.assertRefused("ResourceNotFoundException", 404, missing,
                () -> updateAlias(real, r, nowhere, nowhere.replace("0.1", "0.2")));
        assertEquals(Map.of("2", 0.1), real.getAlias("us-east-1", "my-fn", "production").getRoutingConfig());
        updateAlias(real, r, nowhere, WITHOUT_DESCRIPTION);
        assertTrue(new LambdaVersionAliasCfnProvisioner(real, uncheckedFunctions(real), concurrency, deployments)
                .rollbackUpdate(r, event -> {}));
        assertEquals("9", real.getAlias("us-east-1", "my-fn", "production").getFunctionVersion());

        real.updateAlias("us-east-1", "my-fn", "production", "1", null, null);
        goBack(real, r, WITHOUT_DESCRIPTION, nowhere);
        assertEquals("9", real.getAlias("us-east-1", "my-fn", "production").getFunctionVersion());
        real.deleteAlias("us-east-1", "my-fn", "production");
        goBack(real, r, WITHOUT_DESCRIPTION, nowhere);
        assertEquals("9", real.getAlias("us-east-1", "my-fn", "production").getFunctionVersion());
    }

    /** As RollbackStack provisions an alias, one that is gone too. */
    private void goBack(LambdaService real, StackResource r, String previous, String current) throws Exception {
        JsonNode before = mapper.readTree(previous);
        JsonNode after = mapper.readTree(current);
        new LambdaVersionAliasCfnProvisioner(real, uncheckedFunctions(real), concurrency, deployments)
                .provision(r, after, new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1",
                        "000000000000", "my-stack", r.getPhysicalId(), event -> {}, before,
                        PropertyChanges.between("AWS::Lambda::Alias", true, before, after).goingBack()));
    }

    // --- ProvisionedConcurrencyConfig ---

    private static final String WITH_PROVISIONED = """
            {"FunctionName":"my-fn","Name":"production","FunctionVersion":"3",
             "ProvisionedConcurrencyConfig":{"ProvisionedConcurrentExecutions":"2"}}
            """;
    private static final String WITHOUT_PROVISIONED = """
            {"FunctionName":"my-fn","Name":"production","FunctionVersion":"3"}
            """;

    @Test
    void declaredProvisionedConcurrencyIsAllocatedOnTheAlias() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        provisioner.provision(r, mapper.readTree(WITH_PROVISIONED), ctx());

        verify(concurrency).put("us-east-1", "my-fn", "production", 2, "000000000000");
        assertEquals(ALIAS_ARN, r.getPhysicalId());
    }

    @Test
    void provisionedConcurrencyWithoutExecutionsFails() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        String properties = WITH_PROVISIONED.replace("\"ProvisionedConcurrentExecutions\":\"2\"", "");

        assertThrows(AwsException.class,
                () -> provisioner.provision(r, mapper.readTree(properties), ctx()));
        verifyNoInteractions(lambda);
    }

    @Test
    void provisionedConcurrencyThatIsNotAnObjectFailsBeforeTheAliasIsWritten() throws Exception {
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        String properties = WITHOUT_PROVISIONED.replace("\"3\"}", "\"3\",\"ProvisionedConcurrencyConfig\":\"2\"}");

        assertThrows(AwsException.class,
                () -> provisioner.provision(r, mapper.readTree(properties), ctx()));
        verifyNoInteractions(lambda);
    }

    @Test
    void droppedProvisionedConcurrencyIsDeletedBeforeTheAliasMoves() throws Exception {
        doReturn(alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("4"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        r.setPhysicalId(ALIAS_ARN);

        provisioner.provision(r, mapper.readTree(WITHOUT_PROVISIONED.replace("\"3\"", "\"4\"")),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", ALIAS_ARN, WITH_PROVISIONED));

        InOrder order = inOrder(concurrency, lambda);
        order.verify(concurrency).delete("us-east-1", "my-fn", "production", "000000000000");
        order.verify(lambda).updateAlias(eq("us-east-1"), eq("my-fn"), eq("production"), eq("4"), isNull(), any());
    }

    @Test
    void aRefusedAllocationDeletesTheAliasItCreatedAndKeepsTheRefusal() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        AwsException refusal = new AwsException("InvalidParameterValueException", "capacity", 400);
        doThrow(refusal).when(concurrency).put(any(), any(), any(), anyInt(), anyString());
        doThrow(new AwsException("ServiceException", "cleanup failed", 500))
                .when(lambda).deleteAlias("us-east-1", "my-fn", "production");
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(r, mapper.readTree(WITH_PROVISIONED), ctx()));

        assertEquals(refusal, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        verify(lambda).deleteAlias("us-east-1", "my-fn", "production");
    }

    @Test
    void provisionedConcurrencyDroppedFromTheTemplateIsDeletedOnUpdate() throws Exception {
        doReturn(alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        r.setPhysicalId(ALIAS_ARN);

        provisioner.provision(r, mapper.readTree(WITHOUT_PROVISIONED),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", ALIAS_ARN, WITH_PROVISIONED));

        verify(concurrency).delete("us-east-1", "my-fn", "production", "000000000000");
        verify(concurrency, never()).put(any(), any(), any(), anyInt(), anyString());
    }

    @Test
    void aliasThatNeverDeclaredProvisionedConcurrencyLeavesItAlone() throws Exception {
        doReturn(alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        r.setPhysicalId(ALIAS_ARN);

        provisioner.provision(r, mapper.readTree(WITHOUT_PROVISIONED),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", ALIAS_ARN, WITHOUT_PROVISIONED));

        verify(concurrency, never()).put(any(), any(), any(), anyInt(), anyString());
        verify(concurrency, never()).delete(any(), any(), any(), anyString());
    }

    @Test
    void unchangedProvisionedConcurrencyIsNotPutAgainWhenTheAliasMoves() throws Exception {
        doReturn(alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("4"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        r.setPhysicalId(ALIAS_ARN);

        provisioner.provision(r, mapper.readTree(WITH_PROVISIONED.replace("\"3\"", "\"4\"")),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", ALIAS_ARN, WITH_PROVISIONED));

        verify(concurrency, never()).put(any(), any(), any(), anyInt(), anyString());
        verify(concurrency, never()).delete(any(), any(), any(), anyString());
        // Once for what a rollback puts back and once for whether it is ready on the new version.
        verify(concurrency, times(2)).get("us-east-1", "my-fn", "production", "000000000000");
    }

    @Test
    void aliasMovedOntoAVersionWhoseAllocationFailsFailsTheUpdate() throws Exception {
        doReturn(alias("3")).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("4"));
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenReturn(provisionedStatus("READY", null), provisionedStatus("IN_PROGRESS", null),
                        provisionedStatus("FAILED", "Init failed for version 4"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        r.setPhysicalId(ALIAS_ARN);

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> new LambdaVersionAliasCfnProvisioner(lambda, functions, concurrency, deployments,
                        Duration.ofSeconds(5), Duration.ofMillis(1))
                        .provision(r, mapper.readTree(WITH_PROVISIONED.replace("\"3\"", "\"4\"")),
                                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", ALIAS_ARN,
                                        WITH_PROVISIONED)));

        assertTrue(thrown.getMessage().contains("Init failed for version 4"), thrown.getMessage());
        verify(lambda).restoreAlias("us-east-1", "my-fn", "production", "3", null, Map.of());
        verify(concurrency).put("us-east-1", "my-fn", "production", 2, "000000000000");
        verify(lambda, never()).deleteAlias(any(), any(), any());
    }

    @Test
    void putWaitsWhileThePreviousAllocationIsStillStopping() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        doThrow(new ProvisionedAllocationRetiringException())
                .doReturn(provisionedStatus("IN_PROGRESS", null))
                .when(concurrency).put("us-east-1", "my-fn", "production", 2, "000000000000");
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        provisioner.provision(r, mapper.readTree(WITH_PROVISIONED), ctx());

        verify(concurrency, times(2)).put("us-east-1", "my-fn", "production", 2, "000000000000");
        assertEquals(ALIAS_ARN, r.getPhysicalId());
    }

    @Test
    void renamedAliasGetsItsUnchangedProvisionedConcurrency() throws Exception {
        LambdaAlias renamed = alias("3");
        renamed.setName("live");
        renamed.setAliasArn("arn:aws:lambda:us-east-1:000000000000:function:my-fn:live");
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(renamed);
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");
        r.setPhysicalId(ALIAS_ARN);

        provisioner.provision(r, mapper.readTree(WITH_PROVISIONED.replace("\"production\"", "\"live\"")),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", ALIAS_ARN, WITH_PROVISIONED));

        verify(concurrency).put("us-east-1", "my-fn", "live", 2, "000000000000");
    }

    @Test
    void aliasCompletesOnlyOnceItsAllocationIsReady() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        when(concurrency.put(any(), any(), any(), anyInt(), anyString()))
                .thenReturn(provisionedStatus("IN_PROGRESS", null));
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenReturn(provisionedStatus("IN_PROGRESS", null), provisionedStatus("READY", null));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        new LambdaVersionAliasCfnProvisioner(lambda, functions, concurrency, deployments,
                Duration.ofSeconds(5), Duration.ofMillis(1))
                .provision(r, mapper.readTree(WITH_PROVISIONED), ctx());

        verify(concurrency, times(2)).get("us-east-1", "my-fn", "production", "000000000000");
        assertEquals(ALIAS_ARN, r.getPhysicalId());
    }

    @Test
    void aFailedAllocationFailsTheAliasWithTheInitializationError() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        when(concurrency.put(any(), any(), any(), anyInt(), anyString()))
                .thenReturn(provisionedStatus("IN_PROGRESS", null));
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenReturn(provisionedStatus("FAILED", "Runtime exited with error: exit status 1"));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> provisioner.provision(r, mapper.readTree(WITH_PROVISIONED), ctx()));

        assertTrue(thrown.getMessage().contains("Runtime exited with error: exit status 1"), thrown.getMessage());
        verify(lambda).deleteAlias("us-east-1", "my-fn", "production");
    }

    @Test
    void anAllocationThatNeverBecomesReadyFailsTheAlias() throws Exception {
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(alias("3"));
        when(concurrency.put(any(), any(), any(), anyInt(), anyString()))
                .thenReturn(provisionedStatus("IN_PROGRESS", null));
        when(concurrency.get(any(), any(), any(), anyString())).thenReturn(provisionedStatus("IN_PROGRESS", null));
        StackResource r = resource("AWS::Lambda::Alias", "MyFuncAliasproduction");

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> new LambdaVersionAliasCfnProvisioner(lambda, functions, concurrency, deployments,
                        Duration.ofMillis(20), Duration.ofMillis(1))
                        .provision(r, mapper.readTree(WITH_PROVISIONED), ctx()));

        assertTrue(thrown.getMessage().contains("READY"), thrown.getMessage());
        verify(lambda).deleteAlias("us-east-1", "my-fn", "production");
    }

    @Test
    void aCommittedAliasUpdateLeavesNothingForALaterRollbackToRestore() {
        LambdaAlias prior = alias("2");
        prior.setDescription("previous");
        LambdaAlias updated = alias("3");
        doReturn(prior, updated).when(lambda).getAlias("us-east-1", "my-fn", "production");
        when(lambda.updateAlias(any(), any(), any(), any(), any(), any())).thenReturn(updated);
        when(concurrency.get("us-east-1", "my-fn", "production", "000000000000"))
                .thenReturn(capacity("READY", 2, null));
        when(concurrency.put("us-east-1", "my-fn", "production", 2, "000000000000"))
                .thenReturn(capacity("READY", 2, null));
        StackResource resource = resource("AWS::Lambda::Alias", "Alias");
        resource.setPhysicalId(ALIAS_ARN);
        provisioner.provision(resource, aliasProperties(),
                updateContext(updatePolicy("new-group"), updatePolicy("previous-group")));
        assertTrue(resource.getAttributes().containsKey("__FlociLambdaAliasUpdateSnapshot"));
        resource.getAttributes().put(LambdaAliasDeployment.DEPLOYMENT_ATTR, "forward-deployment");

        provisioner.completeUpdate(resource);

        assertFalse(resource.getAttributes().containsKey("__FlociLambdaAliasUpdateSnapshot"));
        assertFalse(resource.getAttributes().containsKey(LambdaAliasDeployment.DEPLOYMENT_ATTR));
        Mockito.clearInvocations(lambda, deployments, concurrency);
        provisioner.rollbackUpdate(resource, event -> {});
        verify(lambda, never()).updateAlias(any(), any(), any(), any(), any(), any());
        verify(deployments, never()).stopBeforeRestore(any(), any(), any());
        verify(deployments, never()).shift(any(), any(), any(), any(), any(), any());
    }
}
