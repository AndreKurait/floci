package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.LambdaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The key a stack sets on a function is set as the role the stack runs as: the role a customer managed key must allow
 * to create a grant and encrypt. A user, or a stack with no signed caller, has no role for the check to evaluate, so the
 * key is set as before.
 */
class LambdaCfnProvisionerEnvironmentKeyTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/stack-role";
    private static final String SESSION_ARN = "arn:aws:sts::000000000000:assumed-role/stack-role/AWSCloudFormation";
    private static final String USER_ARN = "arn:aws:iam::000000000000:user/deployer";
    private static final String KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:my-fn";

    private final LambdaService lambda = mock(LambdaService.class);
    private final LambdaCfnProvisioner provisioner = new LambdaCfnProvisioner(
            lambda, mock(LambdaLayerService.class), mock(S3Service.class), null);

    private static ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, REGION, ACCOUNT, "my-stack", priorPhysicalId);
    }

    private static ExecutionIdentity assumedRole() {
        CallerArns caller = new CallerArns(SESSION_ARN, ROLE_ARN, CallerArns.TYPE_ASSUMED_ROLE, null, null);
        return new ExecutionIdentity(caller, CallerContext.of(List.of()), true);
    }

    private static ExecutionIdentity user() {
        CallerArns caller = new CallerArns(USER_ARN, USER_ARN, CallerArns.TYPE_USER, null, "deployer");
        return new ExecutionIdentity(caller, CallerContext.of(List.of()), true);
    }

    private static StackResource function(String physicalId) {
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

    private static ObjectNode props() {
        return JacksonConfig.jsonMapper().createObjectNode()
                .put("FunctionName", "my-fn").put("KMSKeyArn", KEY_ARN).put("Description", "changed");
    }

    private static LambdaFunction lambdaFunction() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-fn");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setPackageType("Zip");
        return fn;
    }

    private LambdaFunction existingFunction() {
        LambdaFunction existing = lambdaFunction();
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(existing);
        when(lambda.updateFunctionConfiguration(anyString(), anyString(), anyMap(), any(Caller.class)))
                .thenReturn(existing);
        when(lambda.updateFunctionConfiguration(anyString(), anyString(), anyMap())).thenReturn(existing);
        when(lambda.updateFunctionCode(anyString(), anyString(), anyMap())).thenReturn(existing);
        when(lambda.listTags(FUNCTION_ARN)).thenReturn(new HashMap<>());
        return existing;
    }

    @Test
    void aStackRunAsARoleCreatesAFunctionAsThatRole() {
        when(lambda.createFunction(anyString(), anyMap(), any(Caller.class))).thenReturn(lambdaFunction());

        CloudFormationExecutionScope.run(assumedRole(),
                () -> provisioner.provision(function(null), props(), ctx(null)));

        verify(lambda).createFunction(eq(REGION), anyMap(), eq(Caller.role(ROLE_ARN)));
        verify(lambda, never()).createFunction(anyString(), anyMap());
    }

    @Test
    void aStackRunAsARoleUpdatesAFunctionsConfigurationAsThatRole() {
        existingFunction();

        CloudFormationExecutionScope.run(assumedRole(),
                () -> provisioner.provision(function("my-fn"), props(), ctx("my-fn")));

        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), anyMap(), eq(Caller.role(ROLE_ARN)));
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap());
    }

    @Test
    void aRefusalOfTheRoleFailsTheResourceAndIsNotSwallowed() {
        AwsException refused = new AwsException("AccessDeniedException", "not allowed to use the key", 403);
        when(lambda.createFunction(anyString(), anyMap(), any(Caller.class))).thenThrow(refused);

        AwsException thrown = assertThrows(AwsException.class, () -> CloudFormationExecutionScope.run(assumedRole(),
                () -> provisioner.provision(function(null), props(), ctx(null))));

        assertEquals(refused, thrown);
    }

    @Test
    void aStackRunAsAnIamUserSetsTheKeyWithoutACheck() {
        when(lambda.createFunction(anyString(), anyMap())).thenReturn(lambdaFunction());

        CloudFormationExecutionScope.run(user(),
                () -> provisioner.provision(function(null), props(), ctx(null)));

        verify(lambda).createFunction(eq(REGION), anyMap());
        verify(lambda, never()).createFunction(anyString(), anyMap(), any(Caller.class));
    }

    @Test
    void aStackWithNoSignedCallerSetsTheKeyWithoutACheck() {
        when(lambda.createFunction(anyString(), anyMap())).thenReturn(lambdaFunction());

        provisioner.provision(function(null), props(), ctx(null));

        verify(lambda).createFunction(eq(REGION), anyMap());
        verify(lambda, never()).createFunction(anyString(), anyMap(), any(Caller.class));
    }
}
