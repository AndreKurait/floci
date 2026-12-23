package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.LambdaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The key a stack sets or removes on a function is checked as whoever runs the stack operation, as the identity
 * {@link CfnOperationCaller} names: the stack's execution role or the caller of the operation, whether that is a role
 * with its session policies, an IAM user or a federated user. An operation that names nobody is refused by what checks
 * the key, never let through, and the function is never written by the overloads that check nobody.
 */
class LambdaCfnProvisionerEnvironmentKeyTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/stack-role";
    private static final String SESSION_ARN = "arn:aws:sts::000000000000:assumed-role/stack-role/AWSCloudFormation";
    private static final String USER_ARN = "arn:aws:iam::000000000000:user/deployer";
    private static final String FEDERATED_ARN = "arn:aws:sts::000000000000:federated-user/deployer";
    private static final String KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:my-fn";
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";
    private static final String SESSION_POLICY = "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"kms:*\","
            + "\"Resource\":\"" + KEY_ARN + "\"}}";

    private final LambdaService lambda = mock(LambdaService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final RequestContext requestContext = mock(RequestContext.class);
    private final LambdaCfnProvisioner provisioner;

    @SuppressWarnings("unchecked")
    LambdaCfnProvisionerEnvironmentKeyTest() {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(enforcement.enforces()).thenReturn(true);
        when(requestContext.getAccessKeyId()).thenThrow(new ContextNotActiveException());
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        GetStackOutputRoleAuthorizer roleAuthorizer = new GetStackOutputRoleAuthorizer(mock(IamService.class),
                mock(AssumeRolePolicyEvaluator.class), new IamPolicyEvaluator(JacksonConfig.jsonMapper()), config,
                mock(ServiceRoleAuthorizer.class), requestContext, scps);
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(regions.partitionForRegion(REGION)).thenReturn("aws");
        provisioner = new LambdaCfnProvisioner(lambda, mock(LambdaLayerService.class), mock(S3Service.class), null,
                new CfnOperationCaller(roleAuthorizer, enforcement, regions,
                        mock(RoleResourceAccessAuthorizer.class)));
    }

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

    /** The session of a role the stack runs as, with the session policy it was assumed with. */
    private static ExecutionIdentity assumedRole() {
        CallerArns caller = new CallerArns(SESSION_ARN, ROLE_ARN, CallerArns.TYPE_ASSUMED_ROLE, null, null);
        return new ExecutionIdentity(caller, new CallerContext(List.of(ALLOW), SESSION_POLICY, null, null, ROLE_ARN),
                true);
    }

    private static ExecutionIdentity user() {
        CallerArns caller = new CallerArns(USER_ARN, USER_ARN, CallerArns.TYPE_USER, null, "deployer");
        return new ExecutionIdentity(caller, CallerContext.of(List.of(ALLOW)), true);
    }

    private static ExecutionIdentity federatedUser() {
        CallerArns caller = new CallerArns(FEDERATED_ARN, FEDERATED_ARN, CallerArns.TYPE_FEDERATED_USER, null,
                "deployer");
        return new ExecutionIdentity(caller, CallerContext.of(List.of(ALLOW)), true);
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
                .put("FunctionName", "my-fn").put("KmsKeyArn", KEY_ARN).put("Description", "changed");
    }

    private static LambdaFunction lambdaFunction() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-fn");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setPackageType("Zip");
        return fn;
    }

    private void existingFunction() {
        LambdaFunction existing = lambdaFunction();
        when(lambda.getFunction(REGION, "my-fn")).thenReturn(existing);
        when(lambda.updateFunctionConfiguration(anyString(), anyString(), anyMap(), any(Caller.class)))
                .thenReturn(existing);
        when(lambda.updateFunctionCode(anyString(), anyString(), anyMap(), any(Caller.class))).thenReturn(existing);
        when(lambda.listTags(FUNCTION_ARN)).thenReturn(new HashMap<>());
    }

    private Caller createdAs() {
        ArgumentCaptor<Caller> caller = ArgumentCaptor.forClass(Caller.class);
        verify(lambda).createFunction(eq(REGION), anyMap(), caller.capture());
        verify(lambda, never()).createFunction(anyString(), anyMap());
        return caller.getValue();
    }

    private Caller updatedAs() {
        ArgumentCaptor<Caller> caller = ArgumentCaptor.forClass(Caller.class);
        verify(lambda).updateFunctionConfiguration(eq(REGION), eq("my-fn"), anyMap(), caller.capture());
        verify(lambda, never()).updateFunctionConfiguration(anyString(), anyString(), anyMap());
        return caller.getValue();
    }

    @Test
    void aStackRunAsARoleCreatesAFunctionAsThatRolesSessionWithItsSessionPolicy() {
        when(lambda.createFunction(anyString(), anyMap(), any(Caller.class))).thenReturn(lambdaFunction());

        CloudFormationExecutionScope.run(assumedRole(),
                () -> provisioner.provision(function(null), props(), ctx(null)));

        Caller.Session caller = (Caller.Session) createdAs();
        assertEquals(ROLE_ARN, caller.session().principalArn());
        assertEquals(SESSION_POLICY, caller.policies().sessionPolicyDocument());
    }

    @Test
    void aStackRunAsARoleUpdatesAFunctionsConfigurationAsThatRolesSessionWithItsSessionPolicy() {
        existingFunction();

        CloudFormationExecutionScope.run(assumedRole(),
                () -> provisioner.provision(function("my-fn"), props(), ctx("my-fn")));

        Caller.Session caller = (Caller.Session) updatedAs();
        assertEquals(ROLE_ARN, caller.session().principalArn());
        assertEquals(SESSION_POLICY, caller.policies().sessionPolicyDocument());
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
    void aStackRunAsAnIamUserCreatesAFunctionAsThatUser() {
        when(lambda.createFunction(anyString(), anyMap(), any(Caller.class))).thenReturn(lambdaFunction());

        CloudFormationExecutionScope.run(user(),
                () -> provisioner.provision(function(null), props(), ctx(null)));

        Caller.Session caller = (Caller.Session) createdAs();
        assertEquals(USER_ARN, caller.session().principalArn());
        assertEquals(List.of(ALLOW), caller.policies().identityPolicies());
    }

    @Test
    void aStackRunAsAnIamUserUpdatesAFunctionsConfigurationAsThatUser() {
        existingFunction();

        CloudFormationExecutionScope.run(user(),
                () -> provisioner.provision(function("my-fn"), props(), ctx("my-fn")));

        assertEquals(USER_ARN, ((Caller.Session) updatedAs()).session().principalArn());
    }

    @Test
    void aStackRunAsAFederatedUserCreatesAFunctionAsThatUser() {
        when(lambda.createFunction(anyString(), anyMap(), any(Caller.class))).thenReturn(lambdaFunction());

        CloudFormationExecutionScope.run(federatedUser(),
                () -> provisioner.provision(function(null), props(), ctx(null)));

        assertEquals(FEDERATED_ARN, ((Caller.Session) createdAs()).session().principalArn());
    }

    @Test
    void aStackRunAsAFederatedUserUpdatesAFunctionsConfigurationAsThatUser() {
        existingFunction();

        CloudFormationExecutionScope.run(federatedUser(),
                () -> provisioner.provision(function("my-fn"), props(), ctx("my-fn")));

        assertEquals(FEDERATED_ARN, ((Caller.Session) updatedAs()).session().principalArn());
    }

    @Test
    void aStackWithNoSignedCallerCreatesAFunctionAsNobodyWhichTheKeyCheckRefuses() {
        when(lambda.createFunction(anyString(), anyMap(), any(Caller.class))).thenReturn(lambdaFunction());

        provisioner.provision(function(null), props(), ctx(null));

        assertEquals(Caller.session(null, null), createdAs());
    }

    @Test
    void aStackWithNoSignedCallerUpdatesAFunctionsConfigurationAsNobodyWhichTheKeyCheckRefuses() {
        existingFunction();

        provisioner.provision(function("my-fn"), props(), ctx("my-fn"));

        assertEquals(Caller.session(null, null), updatedAs());
    }

    @Test
    void withIamEnforcementOffNoCallerIsNamed() {
        when(enforcement.enforces()).thenReturn(false);
        when(lambda.createFunction(anyString(), anyMap(), (Caller) isNull())).thenReturn(lambdaFunction());

        provisioner.provision(function(null), props(), ctx(null));

        assertNull(createdAs());
    }
}
