package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudformation.model.TemplateStage;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetProvisionedConcurrencyConfigResponse;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SDK requests create actual Docker Lambda workers through the CFN alias declaration. */
@QuarkusTest
@Timeout(720)
class CloudFormationLambdaProvisionedConcurrencySdkTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STACK = "provisioned";
    private static final String FUNCTION = "provisioned-function";
    private static final String ROLE = "provisioned-role";
    /** A stack waits for the containers of its declared capacity. */
    private static final Duration STACK_DEADLINE = Duration.ofSeconds(330);

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final CloudFormationClient cfn = account.client(CloudFormationClient.builder());
    private final LambdaClient lambda = account.client(LambdaClient.builder());
    private final IamClient iam = account.client(IamClient.builder());
    private String stackId;

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void stackInitializesResizesAndRemovesItsDeclaredCapacity(boolean sam, boolean noValue) {
        create(template(sam, true, noValue, false, "initial"), "CREATE_COMPLETE");
        String version = aliasVersion();
        assertTrue(version.matches("[0-9]+"));
        String physical = aliasPhysicalId(sam);
        assertEquals(functionArn() + ":live", physical);
        assertReady(1);
        invoke(1);

        update(template(sam, true, noValue, false, "initial"), 2, true);

        assertEquals(version, aliasVersion());
        assertEquals(physical, aliasPhysicalId(sam));
        assertReady(2);
        invoke(2);

        update(template(sam, noValue, noValue, false, "initial"), 2, false);

        assertCapacityAbsent();
        assertEquals(version, aliasVersion());
        assertEquals(physical, aliasPhysicalId(sam));
        delete();
        assertFunctionAndRoleAbsent();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void initializationFailureRollsBackTheDeclaringStack(boolean sam) {
        create(template(sam, true, false, true, "broken"), "ROLLBACK_COMPLETE");
        List<StackEvent> events = events();

        assertTrue(events.stream().anyMatch(event -> "AWS::Lambda::Alias".equals(event.resourceType())
                && "CREATE_FAILED".equals(event.resourceStatusAsString())
                && event.resourceStatusReason() != null
                && event.resourceStatusReason().toLowerCase(Locale.ROOT).contains("initialization")));
        String logicalAlias = sam ? "FunctionAliaslive" : "Alias";
        List<StackEvent> deletedAliases = events.stream().filter(event -> stackId.equals(event.stackId())
                && logicalAlias.equals(event.logicalResourceId())
                && "AWS::Lambda::Alias".equals(event.resourceType())
                && "DELETE_COMPLETE".equals(event.resourceStatusAsString())
                && ("arn:aws:lambda:us-east-1:" + account.id() + ":function:" + FUNCTION + ":live")
                        .equals(event.physicalResourceId())).toList();
        assertEquals(1, deletedAliases.size());
        if (!sam) {
            List<StackEvent> versionDeletes = events.stream().filter(event -> stackId.equals(event.stackId())
                    && "Version".equals(event.logicalResourceId())
                    && "AWS::Lambda::Version".equals(event.resourceType())
                    && ("arn:aws:lambda:us-east-1:" + account.id() + ":function:" + FUNCTION + ":1")
                            .equals(event.physicalResourceId())
                    && "DELETE_IN_PROGRESS".equals(event.resourceStatusAsString())).toList();
            assertEquals(1, versionDeletes.size());
            assertFalse(deletedAliases.getFirst().timestamp().isAfter(versionDeletes.getFirst().timestamp()));
            assertTrue(events.stream().anyMatch(event -> stackId.equals(event.stackId())
                    && "Version".equals(event.logicalResourceId())
                    && "AWS::Lambda::Version".equals(event.resourceType())
                    && versionDeletes.getFirst().physicalResourceId().equals(event.physicalResourceId())
                    && "DELETE_COMPLETE".equals(event.resourceStatusAsString())));
        }
        assertFunctionAndRoleAbsent();
        delete();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updateWithoutADeclarationPreservesTheExternalAllocation(boolean sam) {
        create(template(sam, false, false, false, "initial"), "CREATE_COMPLETE");
        String version = aliasVersion();
        String physical = aliasPhysicalId(sam);
        lambda.putProvisionedConcurrencyConfig(request -> request.functionName(FUNCTION)
                .qualifier("live").provisionedConcurrentExecutions(1));
        awaitReady(1);
        invoke(1);

        update(withAliasDescription(sam, "changed"), 1, true);

        assertTrue(events().stream().anyMatch(event -> stackId.equals(event.stackId())
                && (sam ? "FunctionAliaslive" : "Alias").equals(event.logicalResourceId())
                && physical.equals(event.physicalResourceId())
                && "AWS::Lambda::Alias".equals(event.resourceType())
                && "UPDATE_COMPLETE".equals(event.resourceStatusAsString())));
        assertEquals(version, aliasVersion());
        assertEquals(physical, aliasPhysicalId(sam));
        assertEquals("changed", lambda.getAlias(request -> request.functionName(FUNCTION)
                .name("live")).description());
        assertReady(1);
        invoke(3);
        delete();
        assertFunctionAndRoleAbsent();
    }

    private String template(boolean sam, boolean declared, boolean noValue, boolean broken, String description) {
        String code = broken ? "raise RuntimeError('intentional initialization failure')\n" : """
                import os
                def handler(event, context):
                    return {'initialization': os.environ.get('AWS_LAMBDA_INITIALIZATION_TYPE'),
                            'value': event['value'], 'version': context.function_version}
                """;
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("FunctionName", FUNCTION);
        properties.put("Runtime", "python3.12");
        properties.put("Handler", "index.handler");
        properties.put("Role", Map.of("Fn::GetAtt", List.of("Role", "Arn")));
        properties.put("MemorySize", 128);
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("Role", Map.of("Type", "AWS::IAM::Role", "Properties", Map.of("RoleName", ROLE,
                "AssumeRolePolicyDocument", Map.of("Version", "2012-10-17", "Statement", List.of(
                        Map.of("Effect", "Allow", "Principal", Map.of("Service", "lambda.amazonaws.com"),
                                "Action", "sts:AssumeRole"))))));
        resources.put("Function", Map.of("Type", sam ? "AWS::Serverless::Function" : "AWS::Lambda::Function",
                "Properties", properties));
        Map<String, Object> alias;
        if (sam) {
            properties.put("InlineCode", code);
            properties.put("AutoPublishAlias", "live");
            alias = properties;
        } else {
            properties.put("Code", Map.of("ZipFile", code));
            resources.put("Version", Map.of("Type", "AWS::Lambda::Version",
                    "Properties", Map.of("FunctionName", Map.of("Ref", "Function"))));
            alias = new LinkedHashMap<>();
            alias.put("FunctionName", Map.of("Ref", "Function"));
            alias.put("Name", "live");
            alias.put("FunctionVersion", Map.of("Fn::GetAtt", List.of("Version", "Version")));
            resources.put("Alias", Map.of("Type", "AWS::Lambda::Alias", "Properties", alias));
        }
        if (declared) {
            Map<String, Object> count = Map.of("ProvisionedConcurrentExecutions", Map.of("Ref", "WarmCount"));
            alias.put("ProvisionedConcurrencyConfig", noValue
                    ? Map.of("Fn::If", List.of("KeepCapacity", count, Map.of("Ref", "AWS::NoValue"))) : count);
        }
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("Description", description);
        template.put("Parameters", Map.of("WarmCount", Map.of("Type", "Number", "Default", 1),
                "KeepCapacity", Map.of("Type", "String", "Default", "yes")));
        template.put("Conditions", Map.of("KeepCapacity", Map.of("Fn::Equals",
                List.of(Map.of("Ref", "KeepCapacity"), "yes"))));
        template.put("Resources", resources);
        if (sam) {
            template.put("Transform", "AWS::Serverless-2016-10-31");
        }
        return MAPPER.writeValueAsString(template);
    }

    private String functionArn() {
        return lambda.getFunction(request -> request.functionName(FUNCTION)).configuration().functionArn()
                .replace(":$LATEST", "");
    }

    private String aliasVersion() {
        return lambda.getAlias(request -> request.functionName(FUNCTION).name("live")).functionVersion();
    }

    private String aliasPhysicalId(boolean sam) {
        return cfn.describeStackResource(request -> request.stackName(stackId)
                .logicalResourceId(sam ? "FunctionAliaslive" : "Alias"))
                .stackResourceDetail().physicalResourceId();
    }

    private GetProvisionedConcurrencyConfigResponse capacity() {
        return lambda.getProvisionedConcurrencyConfig(request -> request.functionName(FUNCTION).qualifier("live"));
    }

    private void assertReady(int count) {
        GetProvisionedConcurrencyConfigResponse current = capacity();
        assertEquals("READY", current.statusAsString());
        assertEquals(count, current.requestedProvisionedConcurrentExecutions());
        assertEquals(count, current.allocatedProvisionedConcurrentExecutions());
    }

    private void awaitReady(int count) {
        await().atMost(Duration.ofMinutes(5)).until(() -> {
            GetProvisionedConcurrencyConfigResponse current = capacity();
            assertNotEquals("FAILED", current.statusAsString(), current.toString());
            return "READY".equals(current.statusAsString());
        });
        assertReady(count);
    }

    private void invoke(int value) {
        InvokeResponse response = lambda.invoke(request -> request.functionName(FUNCTION).qualifier("live")
                .payload(SdkBytes.fromUtf8String("{\"value\":" + value + "}")));
        assertEquals(200, response.statusCode());
        assertNull(response.functionError());
        JsonNode result = MAPPER.readTree(response.payload().asUtf8String());
        assertEquals("provisioned-concurrency", result.path("initialization").asString());
        assertEquals(value, result.path("value").asInt());
        assertEquals(aliasVersion(), result.path("version").asString());
        assertEquals(aliasVersion(), response.executedVersion());
    }

    private void assertCapacityAbsent() {
        AwsSdkErrors.assertAwsError("ProvisionedConcurrencyConfigNotFoundException", 404, this::capacity);
    }

    private void assertFunctionAndRoleAbsent() {
        AwsSdkErrors.assertAwsError("ResourceNotFoundException", 404, this::functionArn);
        AwsSdkErrors.assertAwsError("NoSuchEntity", 404, () -> iam.getRole(request -> request.roleName(ROLE)));
    }

    private void create(String template, String expected) {
        stackId = cfn.createStack(request -> request.stackName(STACK).templateBody(template)
                .capabilitiesWithStrings("CAPABILITY_NAMED_IAM")).stackId();
        CfnStackWaits.awaitStatusWithin(stackId, expected, authorization(), STACK_DEADLINE);
    }

    private String authorization() {
        return EnforcementFixtures.auth(account.id(), "cloudformation");
    }

    private String withAliasDescription(boolean sam, String description) {
        String processed = cfn.getTemplate(request -> request.stackName(stackId)
                .templateStage(TemplateStage.PROCESSED)).templateBody();
        ObjectNode template = (ObjectNode) MAPPER.readTree(processed);
        JsonNode alias = template.path("Resources").path(sam ? "FunctionAliaslive" : "Alias");
        assertEquals("AWS::Lambda::Alias", alias.path("Type").asString());
        assertFalse(alias.path("Properties").has("ProvisionedConcurrencyConfig"));
        ((ObjectNode) alias.path("Properties")).put("Description", description);
        return MAPPER.writeValueAsString(template);
    }

    private void update(String template, int count, boolean keep) {
        cfn.updateStack(request -> request.stackName(stackId).templateBody(template)
                .capabilitiesWithStrings("CAPABILITY_NAMED_IAM").parameters(
                        parameter -> parameter.parameterKey("WarmCount").parameterValue(Integer.toString(count)),
                        parameter -> parameter.parameterKey("KeepCapacity").parameterValue(keep ? "yes" : "no")));
        CfnStackWaits.awaitStatusWithin(stackId, "UPDATE_COMPLETE", authorization(), STACK_DEADLINE);
    }

    private void delete() {
        CfnStackWaits.deleteStack(STACK, authorization(), STACK_DEADLINE);
    }

    private List<StackEvent> events() {
        return cfn.describeStackEventsPaginator(request -> request.stackName(stackId)).stackEvents().stream().toList();
    }
}
