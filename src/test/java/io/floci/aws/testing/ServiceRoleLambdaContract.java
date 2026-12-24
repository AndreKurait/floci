package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The service-role contract every API Gateway entry point that invokes a Lambda function with
 * configured credentials must keep: the role {@link #ROLE} in account {@link #OWNER}, trusted by API
 * Gateway and allowed to invoke the qualified {@link #FUNCTION}, resolved through a real
 * {@link ServiceRoleCallAuthorizer} over mocked IAM, SCP and resource-policy lookups. A subclass wires
 * one entry point to {@link #lambda}, {@link #direct} and {@link #roles} and says how to call it, how to
 * set its credentials and how to repoint its function; the cases every entry point shares run here.
 */
public abstract class ServiceRoleLambdaContract {
    protected static final String OWNER = "111122223333";
    protected static final String ROLE = "arn:aws:iam::" + OWNER + ":role/service-role/integration";
    protected static final String FUNCTION = "arn:aws:lambda:us-east-1:" + OWNER + ":function:backend:live";
    protected static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"lambda:InvokeFunction\","
            + "\"Resource\":\"" + FUNCTION + "\"}}";
    protected static final String TRUST = """
            {"Statement":{"Effect":"Allow","Principal":{"Service":"apigateway.amazonaws.com"},
            "Action":"sts:AssumeRole"}}""";

    protected EmulatorConfig config;
    protected IamService iam;
    protected IamRole role;
    protected ResourcePolicyProvider provider;
    protected Instance<ResourcePolicyProvider> providers;
    protected ScpProvider scps;
    protected Instance<ScpProvider> scpInstance;
    protected IamPolicyEvaluator evaluator;
    protected ServiceRoleCallAuthorizer roles;
    protected ServiceCallAuthorizer direct;
    protected LambdaService lambda;

    /** Calls the entry point once and returns the HTTP status it answers with. */
    protected abstract int invoke();

    /** Sets the credentials the entry point invokes its function with. */
    protected abstract void useCredentials(String credentials);

    /** Repoints the entry point's function from {@code backend} to {@code other}, as a concurrent update would. */
    protected abstract void retarget();

    @BeforeEach
    @SuppressWarnings("unchecked")
    protected void mockTheServiceRole() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        iam = mock(IamService.class);
        role = new IamRole();
        role.setRoleName("integration");
        role.setArn(ROLE);
        role.setAssumeRolePolicyDocument(TRUST);
        when(iam.findRole(OWNER, "integration")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW)));
        when(iam.resolveCallerArns(anyString())).thenAnswer(invocation -> Optional.of(new IamService.CallerArns(
                "arn:aws:sts::" + OWNER + ":assumed-role/integration/test-session", ROLE,
                IamService.CallerArns.TYPE_ASSUMED_ROLE, "AROAEXAMPLE:test-session", null,
                role.getPermissionsBoundaryArn() != null)));
        when(iam.resolveCallerContext(anyString(), any(Instant.class)))
                .thenAnswer(invocation -> iam.resolvePrincipalContext(ROLE));
        provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        scps = mock(ScpProvider.class);
        scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(true);
        when(scpInstance.get()).thenReturn(scps);
        evaluator = new IamPolicyEvaluator(mapper);
        roles = new ServiceRoleCallAuthorizer(config, iam,
                new AssumeRolePolicyEvaluator(mapper, evaluator), evaluator, providers, scpInstance,
                mock(IamConditionContextResolver.class));
        direct = mock(ServiceCallAuthorizer.class);
        lambda = mock(LambdaService.class);
    }

    /**
     * Breaks the role grant as {@code cause} names: a missing, misplaced, foreign, other-partition,
     * caller-sentinel or wildcard role, a trust policy for another service or with a source condition, no
     * identity grant, a grant for another qualifier, a denying boundary, SCP or resource policy.
     */
    protected void deny(String cause) {
        switch (cause) {
            case "missing-role" -> when(iam.findRole(OWNER, "integration")).thenReturn(Optional.empty());
            case "wrong-path" -> useCredentials(ROLE.replace("service-role/", "other/"));
            case "foreign-role" -> useCredentials(ROLE.replace(OWNER, "444455556666"));
            case "partition" -> useCredentials(ROLE.replace("arn:aws:", "arn:aws-cn:"));
            case "caller-sentinel" -> useCredentials("arn:aws:iam::*:user/*");
            case "star" -> useCredentials("*");
            case "source-condition" -> role.setAssumeRolePolicyDocument(TRUST.replace("\"Action\":\"sts:AssumeRole\"",
                    "\"Condition\":{\"StringEquals\":{\"aws:SourceAccount\":\"" + OWNER + "\"}},\"Action\":\"sts:AssumeRole\""));
            case "trust" -> role.setAssumeRolePolicyDocument(TRUST.replace("apigateway.amazonaws.com", "events.amazonaws.com"));
            case "identity" -> when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
            case "qualifier" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(CallerContext.of(List.of(ALLOW.replace(":live", ":other"))));
            case "boundary" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(new CallerContext(List.of(ALLOW), null, ALLOW.replace("Allow", "Deny")));
            case "scp" -> when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of(ALLOW.replace("Allow", "Deny"))));
            case "resource" -> when(provider.getResourcePolicies("lambda", FUNCTION)).thenReturn(List.of(
                    new ResourcePolicyProvider.ResourcePolicy(ALLOW.replace("\"Effect\":\"Allow\"",
                            "\"Effect\":\"Deny\",\"Principal\":\"*\""), OWNER)));
            default -> throw new AssertionError(cause);
        }
    }

    @Test
    protected void roleGrantAndRevocationUseSameQualifiedTarget() {
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
        verifyNoInteractions(direct);
    }

    @Test
    protected void retargetDuringPolicyEvaluationCannotChangeInvokedTarget() {
        when(iam.resolvePrincipalContext(ROLE)).thenAnswer(call -> {
            retarget();
            return CallerContext.of(List.of(ALLOW));
        });
        assertEquals(200, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    protected void disabledIamDoesNotResolveConfiguredRole() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals(200, invoke());
        verifyNoInteractions(iam);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    protected void boundaryAttachmentControlsNotPrincipalExclusion(boolean boundary) {
        String deny = """
                {"Statement":{"Effect":"Deny","NotPrincipal":{"AWS":["arn:aws:iam::%s:root","%s"]},
                "Action":"lambda:InvokeFunction","Resource":"%s"}}""".formatted(OWNER, ROLE, FUNCTION);
        when(provider.getResourcePolicies("lambda", FUNCTION)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy(deny, OWNER)));
        if (boundary) {
            role.setPermissionsBoundaryArn("arn:aws:iam::" + OWNER + ":policy/boundary");
            when(iam.resolvePrincipalContext(ROLE)).thenReturn(new CallerContext(List.of(ALLOW), null, ALLOW));
        }
        assertEquals(boundary ? 500 : 200, invoke());
        verify(lambda, times(boundary ? 0 : 1)).invokeTarget(eq("us-east-1"), eq(FUNCTION),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }
}
