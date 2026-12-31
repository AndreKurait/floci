package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The Lambda function CFN provisioner in isolation, for the {@code Tags} property: the create
 * request carries the template's tags, and an in-place update applies the template's set and removes
 * only the keys the previous template had, keeping tags added outside the template.
 */
class LambdaCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final Caller CALLER = Caller.role("arn:aws:iam::000000000000:role/stack-role");
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:";
    private static final String TEMPLATE_TAG_KEYS_ATTR = "FlociLambdaTemplateTagKeys";
    private static final String LAYER_ARN = "arn:aws:lambda:us-east-1:000000000000:layer:shared:";
    private static final String KMS_KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/k1";
    private static final String RUNTIME_VERSION_ARN =
            "arn:aws:lambda:us-east-1::runtime:8eeff65f6809a3ce81507fe733fe09b835899b99481ba22fd75b5a7338290ec1";
    private static final String CSC_ARN =
            "arn:aws:lambda:us-east-1:000000000000:code-signing-config:csc-0123456789abcdef0";

    private final LambdaService lambda = mock(LambdaService.class);
    private final TestTime time = TestTime.create();
    private final CfnResourceAccess resourceAccess = mock(CfnResourceAccess.class);
    private final LambdaCfnProvisioner provisioner = new LambdaCfnProvisioner(
            lambda, mock(LambdaLayerService.class), mock(S3Service.class), null, operationCaller(),
            resourceAccess, time::nanoTime, time::sleepAdvancing);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    /** The caller of the operation the function is written as: what the provisioner hands Lambda's key checks. */
    private static CfnOperationCaller operationCaller() {
        CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
        when(operationCaller.caller(REGION)).thenReturn(CALLER);
        return operationCaller;
    }

    private ProvisionContext ctx() {
        // Literal properties only, so a passthrough engine keeps this isolated.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveLiteralList(any())).thenAnswer(inv ->
                inv.getArgument(0, JsonNode.class).valueStream().map(JsonNodes::asText).toList());
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private ProvisionContext updateCtx(String priorPhysicalId) {
        ProvisionContext create = ctx();
        return new ProvisionContext(create.engine(), create.region(), create.accountId(),
                create.stackName(), priorPhysicalId);
    }

    private StackResource function(String physicalId, String templateTagKeys) {
        StackResource r = function(physicalId);
        r.getAttributes().put(TEMPLATE_TAG_KEYS_ATTR, templateTagKeys);
        return r;
    }

    private StackResource function(String physicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("MyFunction");
        r.setResourceType("AWS::Lambda::Function");
        r.setAttributes(new HashMap<>());
        if (physicalId != null) {
            r.setPhysicalId(physicalId);
            r.getAttributes().put("FlociLambdaFunctionNameMode", "explicit");
            r.getAttributes().put("FlociLambdaPackageType", "Zip");
        }
        return r;
    }

    private ObjectNode props(String functionName, String... keyValues) {
        ObjectNode props = mapper.createObjectNode().put("FunctionName", functionName);
        if (keyValues.length > 0) {
            ArrayNode tags = props.putArray("Tags");
            for (int i = 0; i < keyValues.length; i += 2) {
                tags.add(mapper.createObjectNode().put("Key", keyValues[i]).put("Value", keyValues[i + 1]));
            }
        }
        return props;
    }

    private static LambdaFunction lambdaFunction(String name) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setFunctionArn(FUNCTION_ARN + name);
        fn.setPackageType("Zip");
        return fn;
    }

    private LambdaFunction stubInPlaceUpdate(String name, Map<String, String> currentTags) {
        LambdaFunction existing = lambdaFunction(name);
        when(lambda.getFunction(REGION, name)).thenReturn(existing);
        when(lambda.updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER))).thenReturn(existing);
        when(lambda.restoreFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER))).thenReturn(existing);
        when(lambda.updateFunctionCode(anyString(), anyString(), anyMap(), eq(CALLER))).thenReturn(existing);
        when(lambda.listTags(FUNCTION_ARN + name)).thenReturn(new HashMap<>(currentTags));
        return existing;
    }

    @Test
    void createAppliesRecursiveLoopThroughTheLambdaRecursionApi() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));
        provisioner.provision(function(null), props("my-fn").put("RecursiveLoop", "Allow"), ctx());

        assertFalse(capturedCreateRequest().containsKey("RecursiveLoop"));
        verify(lambda).putFunctionRecursionConfig(REGION, "my-fn", "Allow");
    }

    @Test
    void invalidRecursiveLoopLeavesTheExistingFunctionInPlace() {
        stubInPlaceUpdate("my-fn", Map.of());
        ObjectNode replacement = props("replacement").put("RecursiveLoop", "allow");
        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), replacement, updateCtx("my-fn")));

        assertEquals("ValidationException", error.getErrorCode());
        verify(lambda, never()).createFunction(anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).deleteFunction(anyString(), anyString());
        verify(lambda, never()).putFunctionRecursionConfig(anyString(), anyString(), anyString());
    }

    @Test
    void aLayerWhoeverRunsTheStackMayNotReadIsRefusedBeforeTheFunctionIsCreated() {
        AwsException denied = new AwsException("AccessDenied", "no lambda:GetLayerVersion", 403);
        doThrow(denied).when(resourceAccess).requireAction("lambda:GetLayerVersion", "lambda:CreateFunction",
                layered("my-fn", LAYER_ARN + "1"), REGION);

        assertSame(denied, assertThrows(AwsException.class,
                () -> provisioner.provision(function(null), layered("my-fn", LAYER_ARN + "1"), ctx())));

        verify(lambda, never()).createFunction(anyString(), anyMap(), any());
    }

    @Test
    void anInPlaceUpdateRequiresTheLayersOnlyWhenTheyChange() {
        LambdaFunction existing = stubInPlaceUpdate("my-fn", Map.of());
        existing.setLayers(List.of(LAYER_ARN + "1"));

        provisioner.provision(function("my-fn"), layered("my-fn", LAYER_ARN + "1").put("MemorySize", 512),
                updateCtx("my-fn"));
        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));
        verifyNoInteractions(resourceAccess);

        provisioner.provision(function("my-fn"), layered("my-fn", LAYER_ARN + "1", LAYER_ARN + "2"),
                updateCtx("my-fn"));
        verify(resourceAccess).requireAction("lambda:GetLayerVersion", "lambda:UpdateFunctionConfiguration",
                layered("my-fn", LAYER_ARN + "1", LAYER_ARN + "2"), REGION);
    }

    private ObjectNode layered(String functionName, String... layers) {
        ObjectNode props = props(functionName);
        ArrayNode list = props.putArray("Layers");
        for (String layer : layers) {
            list.add(layer);
        }
        return props;
    }

    /** The security groups and subnets that the stack deletes next are in use until then. */
    @Test
    void aDeletedFunctionIsGoneOnceItsNetworkInterfacesAre() {
        LambdaFunction function = lambdaFunction("my-fn");
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(function);
        when(lambda.holdsNetworkInterfaces(function)).thenReturn(true, true, false);

        provisioner.delete("AWS::Lambda::Function", "my-fn", REGION);

        InOrder order = inOrder(lambda);
        order.verify(lambda).deleteFunction(REGION, "my-fn");
        order.verify(lambda, times(3)).holdsNetworkInterfaces(function);
        assertEquals(TestTime.DEFAULT_START.plusMillis(500), time.now());
    }

    @Test
    void aFunctionWhoseNetworkInterfacesStayFailsItsDeletion() {
        LambdaFunction function = lambdaFunction("my-fn");
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(function);
        when(lambda.holdsNetworkInterfaces(function)).thenReturn(true);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Lambda::Function", "my-fn", REGION));

        assertEquals("The network interfaces of Lambda function my-fn were still in use 20 minutes after its deletion",
                failure.getMessage());
        assertEquals(TestTime.DEFAULT_START.plusSeconds(1200), time.now());
    }

    @Test
    void aFunctionThatIsGoneAlreadyIsNotWaitedFor() {
        when(lambda.getFunction(REGION, "my-fn"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Function not found", 404));

        provisioner.delete("AWS::Lambda::Function", "my-fn", REGION);

        verify(lambda, never()).holdsNetworkInterfaces(any());
    }

    @Test
    void recursionSettingIsAppliedByItsDedicatedApiAndNeverAddedToCreateOrConfiguration() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));
        provisioner.provision(function(null), props("my-fn").put("RecursiveLoop", "Allow"), ctx());
        assertFalse(capturedCreateRequest().containsKey("RecursiveLoop"));
        verify(lambda).putFunctionRecursionConfig(REGION, "my-fn", "Allow");
    }

    @Test
    void malformedRecursionSettingRejectsBeforeCreateReplacementCodeConfigurationOrTags() {
        LambdaFunction existing = stubInPlaceUpdate("my-fn", Map.of("team", "original"));
        existing.setRecursiveLoop("Allow");
        for (JsonNode value : List.of(mapper.getNodeFactory().textNode("allow"),
                mapper.getNodeFactory().textNode(""), mapper.getNodeFactory().numberNode(1),
                mapper.getNodeFactory().booleanNode(true), mapper.createObjectNode(), mapper.createArrayNode())) {
            ObjectNode properties = props("replacement", "team", "changed").put("Description", "changed");
            properties.putObject("Code").put("ZipFile", "exports.handler = () => 'changed';");
            properties.set("RecursiveLoop", value);
            assertThrows(AwsException.class, () -> provisioner.provision(function("my-fn"), properties, updateCtx("my-fn")));
            assertThrows(AwsException.class, () -> provisioner.provision(function(null), properties, ctx()));
        }
        assertEquals("Allow", existing.getRecursiveLoop());
        verify(lambda, never()).createFunction(anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).deleteFunction(anyString(), anyString());
        verify(lambda, never()).updateFunctionCode(anyString(), anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).tagResource(anyString(), anyMap());
        verify(lambda, never()).untagResource(anyString(), any());
        verify(lambda, never()).putFunctionRecursionConfig(anyString(), anyString(), anyString());
    }

    @Test
    void removingTemplateOwnedRecursionSettingResetsDefaultButNeverDeclaredSettingSurvives() {
        stubInPlaceUpdate("my-fn", Map.of()).setRecursiveLoop("Allow");
        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));
        verify(lambda, never()).putFunctionRecursionConfig(anyString(), anyString(), anyString());
        ProvisionContext current = ctx();
        ProvisionContext prior = new ProvisionContext(current.engine(), REGION, "000000000000", "my-stack",
                "my-fn", event -> {}, props("my-fn").put("RecursiveLoop", "Allow"));
        provisioner.provision(function("my-fn"), props("my-fn"), prior);
        verify(lambda).putFunctionRecursionConfig(REGION, "my-fn", "Terminate");
    }

    @Test
    void functionTagsFromTheTemplateReachCreateFunction() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));
        StackResource r = function(null);

        provisioner.provision(r, props("my-fn", "team", "a", "env", "dev"), ctx());

        assertEquals(Map.of("team", "a", "env", "dev"), capturedCreateRequest().get("Tags"));
        assertEquals("env,team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
        verify(lambda, never()).tagResource(anyString(), anyMap());
        verify(lambda, never()).untagResource(anyString(), any());
    }

    @Test
    void createRejectsAnExistingFunctionWithoutTouchingItsTags() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenThrow(
                new AwsException("ResourceConflictException", "Function already exist: my-fn", 409));
        StackResource r = function(null);

        AwsException conflict = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("my-fn", "team", "a", "env", "dev"), ctx()));

        assertEquals("ResourceConflictException", conflict.getErrorCode());
        verify(lambda, never()).getFunction(any(), any());
        verify(lambda, never()).tagResource(any(), any());
        assertFalse(r.getAttributes().containsKey(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void replacementCarriesTheTemplateTagsOnTheNewFunctionAndLeavesTheOldOneToTheCleanup() {
        when(lambda.getFunction(REGION, "old-fn")).thenReturn(lambdaFunction("old-fn"));
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("new-fn"));

        provisioner.provision(function("old-fn"), props("new-fn", "team", "b"), updateCtx("old-fn"));

        assertEquals(Map.of("team", "b"), capturedCreateRequest().get("Tags"));
        verify(lambda, never()).deleteFunction(anyString(), anyString());
        verify(lambda, never()).tagResource(anyString(), anyMap());
    }

    @Test
    void aReplacementWhoseSettingsFailDeletesTheNewFunctionOnly() {
        when(lambda.getFunction(REGION, "old-fn")).thenReturn(lambdaFunction("old-fn"));
        when(lambda.getFunction(REGION, "new-fn")).thenReturn(lambdaFunction("new-fn"));
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("new-fn"));
        AwsException refused = new AwsException("InvalidParameterValueException", "Not enough unreserved concurrency", 400);
        doThrow(refused).when(lambda).putFunctionConcurrency(REGION, "new-fn", 5);

        assertSame(refused, assertThrows(AwsException.class, () -> provisioner.provision(function("old-fn"),
                props("new-fn").put("ReservedConcurrentExecutions", 5), updateCtx("old-fn"))));

        verify(lambda).deleteFunction(REGION, "new-fn");
        verify(lambda, never()).deleteFunction(REGION, "old-fn");
    }

    @Test
    void inPlaceUpdateUntagsOnlyTheKeyTheTemplateDropped() {
        stubInPlaceUpdate("my-fn", Map.of("team", "a", "env", "dev", "oob", "x"));
        StackResource r = function("my-fn", "env,team");

        provisioner.provision(r, props("my-fn", "team", "b"), updateCtx("my-fn"));

        verify(lambda).untagResource(FUNCTION_ARN + "my-fn", List.of("env"));
        verify(lambda).tagResource(FUNCTION_ARN + "my-fn", Map.of("team", "b"));
        verify(lambda, never()).createFunction(anyString(), anyMap(), eq(CALLER));
        assertEquals("team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void unrelatedUpdateOmitsAnUnchangedLegacyOversizedEnvironment() {
        Map<String, String> variables = Map.of("BIG", "x".repeat(5000));
        stubInPlaceUpdate("my-fn", Map.of()).setEnvironment(variables);
        ObjectNode props = props("my-fn").put("Description", "updated description");
        props.putObject("Environment").set("Variables", mapper.valueToTree(variables));

        provisioner.provision(function("my-fn"), props, updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), argThat(request ->
                !request.containsKey("Environment") && "updated description".equals(request.get("Description"))),
                eq(CALLER));
    }

    @Test
    void changedEnvironmentStillReachesLambdaValidation() {
        stubInPlaceUpdate("my-fn", Map.of()).setEnvironment(Map.of("MARKER", "original"));
        Map<String, String> variables = Map.of("BIG", "x".repeat(5000));
        ObjectNode props = props("my-fn");
        props.putObject("Environment").set("Variables", mapper.valueToTree(variables));

        provisioner.provision(function("my-fn"), props, updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), argThat(request ->
                Map.of("Variables", variables).equals(request.get("Environment"))), eq(CALLER));
    }

    @Test
    void removingEnvironmentStillClearsStoredVariables() {
        stubInPlaceUpdate("my-fn", Map.of()).setEnvironment(Map.of("MARKER", "original"));

        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), argThat(request ->
                Map.of("Variables", Map.of()).equals(request.get("Environment"))), eq(CALLER));
    }

    @Test
    void inPlaceUpdateWithTheTagsPropertyGoneUntagsOnlyTheTemplateKeys() {
        stubInPlaceUpdate("my-fn", Map.of("team", "a", "env", "dev", "oob", "x"));
        StackResource r = function("my-fn", "env,team");

        provisioner.provision(r, props("my-fn"), updateCtx("my-fn"));

        verify(lambda).untagResource(eq(FUNCTION_ARN + "my-fn"),
                argThat(keys -> keys.size() == 2 && keys.containsAll(List.of("team", "env"))));
        verify(lambda, never()).tagResource(anyString(), anyMap());
        assertEquals("", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void inPlaceUpdateWithoutRecordedTemplateKeysUntagsNothing() {
        stubInPlaceUpdate("my-fn", Map.of("legacy", "x"));

        provisioner.provision(function("my-fn"), props("my-fn", "team", "b"), updateCtx("my-fn"));

        verify(lambda, never()).untagResource(anyString(), any());
        verify(lambda).tagResource(FUNCTION_ARN + "my-fn", Map.of("team", "b"));
    }

    /** What a rollback hands the provisioner: the attempted properties as prior, the previous ones to restore. */
    private ProvisionContext replayCtx(String physicalId, JsonNode attempted, JsonNode previous) {
        ProvisionContext create = ctx();
        PropertyChanges changes = PropertyChanges.between("AWS::Lambda::Function", true, attempted, previous);
        return new ProvisionContext(create.engine(), create.region(), create.accountId(), create.stackName(),
                physicalId, event -> {}, attempted, changes);
    }

    @Test
    void rollbackWritesBackTheCodeTheAttemptedTemplateReplaced() {
        LambdaFunction running = stubInPlaceUpdate("my-fn", Map.of());
        running.setCodeSha256("sha-of-the-attempted-code");
        ObjectNode previous = props("my-fn");
        previous.putObject("Code").put("ZipFile", "exports.handler = async () => 'original';");
        ObjectNode attempted = props("my-fn");
        attempted.putObject("Code").put("ZipFile", "exports.handler = async () => 'attempted';");
        // The attributes a rollback hands over are the ones the function had before the update.
        StackResource r = function("my-fn");
        r.getAttributes().put("FlociLambdaCodeIdentity",
                "inline:nodejs18.x\nindex.handler\nexports.handler = async () => 'original';");

        provisioner.provision(r, previous, replayCtx("my-fn", attempted, previous));

        // Catches: a rollback that compared the identity recorded before the update with the identity of the
        // code it restores, found them equal, and left the function running the code the update wrote.
        verify(lambda).updateFunctionCode(eq(REGION), eq("my-fn"), argThat(request -> request.containsKey("ZipFile")),
                eq(CALLER));
    }

    /** {@link #replayCtx} as the dispatcher hands it to a rollback, which says the previous properties are put back. */
    private ProvisionContext restoringCtx(String physicalId, JsonNode attempted, JsonNode previous) {
        ProvisionContext replay = replayCtx(physicalId, attempted, previous);
        return new ProvisionContext(replay.engine(), replay.region(), replay.accountId(), replay.stackName(),
                physicalId, replay.progress(), attempted, replay.changes(), null, replay.priorEngine(), null, null,
                new CfnPassedRoles(resourceAccess, true), null);
    }

    @Test
    void rollbackWritesBackTheCodeWhenOnlyTheHandlerOfAnInlineFunctionDiffers() {
        LambdaFunction running = stubInPlaceUpdate("my-fn", Map.of());
        running.setCodeSha256("sha-of-the-attempted-code");
        ObjectNode previous = props("my-fn");
        previous.put("Handler", "index.handler");
        previous.putObject("Code").put("ZipFile", "exports.handler = async () => 'same';");
        ObjectNode attempted = props("my-fn");
        attempted.put("Handler", "main.handler");
        attempted.putObject("Code").put("ZipFile", "exports.handler = async () => 'same';");
        StackResource r = function("my-fn");
        r.getAttributes().put("FlociLambdaCodeIdentity",
                "inline:nodejs18.x\nindex.handler\nexports.handler = async () => 'same';");

        provisioner.provision(r, previous, restoringCtx("my-fn", attempted, previous));

        // Catches: a rollback that looked at the function's own code only when the template's Code differs, which
        // left the zip the attempted Handler named running although the stack reported a complete rollback.
        verify(lambda).updateFunctionCode(eq(REGION), eq("my-fn"), argThat(request -> request.containsKey("ZipFile")),
                eq(CALLER));
    }

    /** A failed update's rollback and a stack going back to its last stable state give the image as the former one. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStackThatGoesBackGivesTheFormerImageAsOne(boolean rollback) {
        LambdaFunction running = stubInPlaceUpdate("my-fn", Map.of());
        running.setPackageType("Image");
        running.setImageUri("attempted:v2");
        ObjectNode previous = props("my-fn").put("PackageType", "Image");
        previous.putObject("Code").put("ImageUri", "former:v1");
        ObjectNode attempted = props("my-fn").put("PackageType", "Image");
        attempted.putObject("Code").put("ImageUri", "attempted:v2");
        when(lambda.restoreFunctionImage(REGION, "my-fn", "former:v1")).thenReturn(running);
        LambdaFunction again = lambdaFunction("my-fn");
        when(lambda.restoreFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(again);
        ProvisionContext back = rollback ? restoringCtx("my-fn", attempted, previous)
                : ProvisionContexts.goingBack("AWS::Lambda::Function", "my-fn", attempted, previous);

        provisioner.provision(function("my-fn"), previous, back);
        verify(lambda).restoreFunctionImage(REGION, "my-fn", "former:v1");

        when(lambda.getFunction(REGION, "my-fn"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Function not found: my-fn", 404));
        provisioner.provision(function("my-fn"), previous, back);
        verify(lambda).restoreFunction(eq(REGION),
                argThat(request -> Map.of("ImageUri", "former:v1").equals(request.get("Code"))), eq(CALLER));
        verify(lambda, never()).updateFunctionCode(anyString(), anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).createFunction(anyString(), anyMap(), eq(CALLER));
    }

    @Test
    void rollbackTakesBackTheTagsTheAttemptedTemplateAdded() {
        stubInPlaceUpdate("my-fn", Map.of("team", "b", "stage", "prod", "added", "yes", "oob", "x"));
        ObjectNode previous = props("my-fn", "team", "a", "stage", "prod");
        ObjectNode attempted = props("my-fn", "team", "b", "added", "yes");
        StackResource r = function("my-fn", "stage,team");

        provisioner.provision(r, previous, replayCtx("my-fn", attempted, previous));

        // Catches: a rollback that untagged only the keys the previous template recorded, which left every
        // tag the attempted template added on the function.
        verify(lambda).untagResource(FUNCTION_ARN + "my-fn", List.of("added"));
        verify(lambda).tagResource(FUNCTION_ARN + "my-fn", Map.of("team", "a", "stage", "prod"));
        assertEquals("stage,team", r.getAttributes().get(TEMPLATE_TAG_KEYS_ATTR));
    }

    @Test
    void addingDurableConfigToANamedFunctionCannotReplaceIt() {
        stubInPlaceUpdate("my-fn", Map.of());
        ObjectNode props = props("my-fn");
        props.putObject("DurableConfig").put("ExecutionTimeout", 60);

        AwsException rejected = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), props, updateCtx("my-fn")));

        assertEquals("Cannot replace Lambda function my-fn without a new FunctionName", rejected.getMessage());
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER));
    }

    @Test
    void aDurableConfigThatIsNotAnObjectLeavesTheFunctionAlone() {
        // A generated name, so treating the value as removed would replace and delete the function.
        String generated = "my-stack-MyFunction-ABCDEFGHIJKL";
        LambdaFunction existing = lambdaFunction(generated);
        existing.setDurableExecutionTimeout(60);
        when(lambda.getFunction(REGION, generated)).thenReturn(existing);
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("replacement"));
        for (JsonNode malformed : List.of(mapper.getNodeFactory().textNode("abc"), mapper.getNodeFactory().textNode(""),
                mapper.getNodeFactory().numberNode(5), mapper.createArrayNode())) {
            StackResource r = function(generated);
            r.getAttributes().put("FlociLambdaFunctionNameMode", "generated");
            ObjectNode props = mapper.createObjectNode();
            props.set("DurableConfig", malformed);

            AwsException rejected = assertThrows(AwsException.class,
                    () -> provisioner.provision(r, props, updateCtx(generated)));

            assertEquals("ValidationError", rejected.getErrorCode());
        }
        verify(lambda, never()).createFunction(anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).deleteFunction(anyString(), anyString());
    }

    @Test
    void aDurableConfigWithoutExecutionTimeoutOrWithAnUnknownMemberIsRejectedOnUpdate() {
        LambdaFunction existing = lambdaFunction("my-fn");
        existing.setDurableExecutionTimeout(60);
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(existing);
        ObjectNode withoutTimeout = props("my-fn");
        withoutTimeout.putObject("DurableConfig").put("RetentionPeriodInDays", 5);
        ObjectNode unknownMember = props("my-fn");
        unknownMember.putObject("DurableConfig").put("ExecutionTimeout", 90).put("executionTimeout", 1);

        AwsException missing = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), withoutTimeout, updateCtx("my-fn")));
        AwsException unknown = assertThrows(AwsException.class,
                () -> provisioner.provision(function("my-fn"), unknownMember, updateCtx("my-fn")));

        assertEquals("AWS::Lambda::Function DurableConfig requires ExecutionTimeout", missing.getMessage());
        assertEquals("AWS::Lambda::Function DurableConfig does not allow the member executionTimeout",
                unknown.getMessage());
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER));
    }

    @Test
    void anExecutionTimeoutBeyondAnIntegerReachesLambdaUnchanged() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));
        ObjectNode props = props("my-fn");
        props.putObject("DurableConfig").put("ExecutionTimeout", 4_294_967_356L);

        provisioner.provision(function(null), props, ctx());

        assertEquals(4_294_967_356L, ((Map<?, ?>) capturedCreateRequest().get("DurableConfig")).get("ExecutionTimeout"));
    }

    @Test
    void aKmsKeyArnTheTemplateDropsIsClearedOnUpdate() {
        LambdaFunction existing = lambdaFunction("my-fn");
        existing.setDurableExecutionTimeout(60);
        existing.setDurableRetentionPeriodInDays(14);
        existing.setDurableKmsKeyArn("arn:aws:kms:us-east-1:000000000000:key/k1");
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(existing);
        when(lambda.updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER))).thenReturn(existing);
        when(lambda.updateFunctionCode(anyString(), anyString(), anyMap(), eq(CALLER))).thenReturn(existing);
        when(lambda.listTags(FUNCTION_ARN + "my-fn")).thenReturn(new HashMap<>());
        ObjectNode props = props("my-fn");
        props.putObject("DurableConfig").put("ExecutionTimeout", 60);

        provisioner.provision(function("my-fn"), props, updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"),
                argThat(request -> "".equals(((Map<?, ?>) request.get("DurableConfig")).get("KMSKeyArn"))),
                eq(CALLER));
        verify(lambda, times(1)).getFunction(REGION, "my-fn");
    }

    /** A template calls the property {@code KmsKeyArn}, Lambda's API {@code KMSKeyArn}. */
    @Test
    void kmsKeyFromTheTemplateReachesCreateFunction() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));

        provisioner.provision(function(null), props("my-fn").put("KmsKeyArn", KMS_KEY_ARN), ctx());

        assertEquals(KMS_KEY_ARN, capturedCreateRequest().get("KMSKeyArn"));
    }

    @Test
    void inPlaceUpdateClearsAKmsKeyTheTemplateDrops() {
        stubInPlaceUpdate("my-fn", Map.of()).setKmsKeyArn(KMS_KEY_ARN);

        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"),
                argThat(request -> request.containsKey("KMSKeyArn") && request.get("KMSKeyArn") == null), eq(CALLER));
    }

    private static ObjectNode withSnapStart(ObjectNode properties, String applyOn) {
        properties.putObject("SnapStart").put("ApplyOn", applyOn);
        return properties;
    }

    /** A function that already has what a template with only a FunctionName asks for. */
    private LambdaFunction stubSettledFunction(String name, String snapStartApplyOn) {
        LambdaFunction existing = stubInPlaceUpdate(name, Map.of());
        existing.setRole("arn:aws:iam::000000000000:role/default");
        existing.setRuntime("nodejs18.x");
        existing.setHandler("index.handler");
        existing.setVpcConfig(new HashMap<>());
        existing.setSnapStartApplyOn(snapStartApplyOn);
        return existing;
    }

    @Test
    void snapStartFromTheTemplateReachesCreateFunctionAndTheGetAttAttributes() {
        LambdaFunction created = lambdaFunction("my-fn");
        created.setSnapStartApplyOn("PublishedVersions");
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(created);
        StackResource resource = function(null);

        provisioner.provision(resource, withSnapStart(props("my-fn"), "PublishedVersions"), ctx());

        assertEquals(Map.of("ApplyOn", "PublishedVersions"), capturedCreateRequest().get("SnapStart"));
        assertEquals("PublishedVersions", resource.getAttributes().get("SnapStartResponse.ApplyOn"));
        assertEquals("Off", resource.getAttributes().get("SnapStartResponse.OptimizationStatus"));
    }

    @Test
    void createWithoutSnapStartSendsAnEmptySettingAndReportsNone() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));
        StackResource resource = function(null);

        provisioner.provision(resource, props("my-fn"), ctx());

        assertEquals(Map.of(), capturedCreateRequest().get("SnapStart"));
        assertEquals("None", resource.getAttributes().get("SnapStartResponse.ApplyOn"));
    }

    @Test
    void inPlaceUpdateTurnsSnapStartOn() {
        stubSettledFunction("my-fn", "None");

        provisioner.provision(function("my-fn"), withSnapStart(props("my-fn"), "PublishedVersions"),
                updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"),
                argThat(request -> Map.of("ApplyOn", "PublishedVersions").equals(request.get("SnapStart"))),
                eq(CALLER));
    }

    @Test
    void inPlaceUpdateTurnsSnapStartOffWhenTheTemplateDropsIt() {
        stubSettledFunction("my-fn", "PublishedVersions");

        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"),
                argThat(request -> Map.of().equals(request.get("SnapStart"))), eq(CALLER));
    }

    @Test
    void inPlaceUpdateWithTheSameSnapStartLeavesTheConfigurationAlone() {
        stubSettledFunction("my-fn", "PublishedVersions");

        provisioner.provision(function("my-fn"), withSnapStart(props("my-fn"), "PublishedVersions"),
                updateCtx("my-fn"));

        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER));
    }

    @Test
    void codeSigningConfigFromTheTemplateReachesCreateFunction() {
        LambdaFunction created = lambdaFunction("my-fn");
        created.setCodeSigningConfigArn(CSC_ARN);
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(created);

        provisioner.provision(function(null), props("my-fn").put("CodeSigningConfigArn", CSC_ARN), ctx());

        assertEquals(CSC_ARN, capturedCreateRequest().get("CodeSigningConfigArn"));
        verify(lambda, never()).attachFunctionCodeSigningConfig(anyString(), anyString(), anyString());
    }

    @Test
    void inPlaceUpdateAttachesANewCodeSigningConfig() {
        stubInPlaceUpdate("my-fn", Map.of());

        provisioner.provision(function("my-fn"), props("my-fn").put("CodeSigningConfigArn", CSC_ARN),
                updateCtx("my-fn"));

        verify(lambda).attachFunctionCodeSigningConfig(REGION, "my-fn", CSC_ARN);
    }

    @Test
    void inPlaceUpdateWithTheSameCodeSigningConfigLeavesItAttached() {
        stubInPlaceUpdate("my-fn", Map.of()).setCodeSigningConfigArn(CSC_ARN);

        provisioner.provision(function("my-fn"), props("my-fn").put("CodeSigningConfigArn", CSC_ARN),
                updateCtx("my-fn"));

        verify(lambda, never()).attachFunctionCodeSigningConfig(anyString(), anyString(), anyString());
        verify(lambda, never()).deleteFunctionCodeSigningConfig(anyString(), anyString());
    }

    @Test
    void blankCodeSigningConfigArnIsLeftForLambdaToReject() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));

        provisioner.provision(function(null), props("my-fn").put("CodeSigningConfigArn", " "), ctx());

        assertEquals(" ", capturedCreateRequest().get("CodeSigningConfigArn"));
    }

    @Test
    void inPlaceUpdateWithTheCodeSigningConfigGoneDetachesIt() {
        stubInPlaceUpdate("my-fn", Map.of()).setCodeSigningConfigArn(CSC_ARN);
        ProvisionContext update = updateCtx("my-fn");

        provisioner.provision(function("my-fn"), props("my-fn"), new ProvisionContext(update.engine(), REGION,
                update.accountId(), update.stackName(), "my-fn", event -> {},
                props("my-fn").put("CodeSigningConfigArn", CSC_ARN)));

        verify(lambda).deleteFunctionCodeSigningConfig(REGION, "my-fn");
    }

    @Test
    void inPlaceUpdateKeepsACodeSigningConfigTheStackNeverDeclared() {
        stubInPlaceUpdate("my-fn", Map.of()).setCodeSigningConfigArn(CSC_ARN);

        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));

        verify(lambda, never()).deleteFunctionCodeSigningConfig(anyString(), anyString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> capturedCreateRequest() {
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(lambda).createFunction(eq(REGION), request.capture(), eq(CALLER));
        return request.getValue();
    }

    @Test
    void createAppliesTheRuntimeManagementConfigThroughItsDedicatedApi() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));
        ObjectNode properties = props("my-fn");
        properties.putObject("RuntimeManagementConfig").put("UpdateRuntimeOn", "Manual")
                .put("RuntimeVersionArn", RUNTIME_VERSION_ARN);

        provisioner.provision(function(null), properties, ctx());

        assertFalse(capturedCreateRequest().containsKey("RuntimeManagementConfig"));
        verify(lambda).putRuntimeManagementConfig(REGION, "my-fn", null, "Manual", RUNTIME_VERSION_ARN);
    }

    @Test
    void aCreateWithoutRuntimeManagementConfigLeavesTheDefaultAlone() {
        when(lambda.createFunction(eq(REGION), anyMap(), eq(CALLER))).thenReturn(lambdaFunction("my-fn"));

        provisioner.provision(function(null), props("my-fn"), ctx());

        verify(lambda, never()).putRuntimeManagementConfig(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void anInPlaceUpdateAppliesTheRuntimeManagementConfig() {
        stubInPlaceUpdate("my-fn", Map.of());
        ObjectNode properties = props("my-fn");
        properties.putObject("RuntimeManagementConfig").put("UpdateRuntimeOn", "FunctionUpdate");

        provisioner.provision(function("my-fn"), properties, updateCtx("my-fn"));

        verify(lambda).putRuntimeManagementConfig(REGION, "my-fn", null, "FunctionUpdate", null);
    }

    @Test
    void anInvalidRuntimeManagementConfigIsRefusedBeforeAnythingChanges() {
        stubInPlaceUpdate("my-fn", Map.of());
        for (String mode : List.of("Sometimes", "Manual")) {
            ObjectNode properties = props("my-fn", "team", "changed").put("Description", "changed");
            properties.putObject("RuntimeManagementConfig").put("UpdateRuntimeOn", mode);

            assertThrows(AwsException.class,
                    () -> provisioner.provision(function("my-fn"), properties, updateCtx("my-fn")));
            assertThrows(AwsException.class, () -> provisioner.provision(function(null), properties, ctx()));
        }

        verify(lambda, never()).createFunction(anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap(), eq(CALLER));
        verify(lambda, never()).tagResource(anyString(), anyMap());
        verify(lambda, never()).putRuntimeManagementConfig(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void removingTemplateOwnedRuntimeManagementConfigResetsAutoButNeverDeclaredOneSurvives() {
        stubInPlaceUpdate("my-fn", Map.of());
        provisioner.provision(function("my-fn"), props("my-fn"), updateCtx("my-fn"));
        verify(lambda, never()).putRuntimeManagementConfig(anyString(), anyString(), any(), anyString(), any());
        ProvisionContext current = ctx();
        ObjectNode before = props("my-fn");
        before.putObject("RuntimeManagementConfig").put("UpdateRuntimeOn", "FunctionUpdate");
        ProvisionContext prior = new ProvisionContext(current.engine(), REGION, "000000000000", "my-stack",
                "my-fn", event -> {}, before);

        provisioner.provision(function("my-fn"), props("my-fn"), prior);

        verify(lambda).putRuntimeManagementConfig(REGION, "my-fn", null, "Auto", null);
    }
}
