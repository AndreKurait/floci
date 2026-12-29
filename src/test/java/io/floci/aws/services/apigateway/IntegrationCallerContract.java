package io.floci.aws.services.apigateway;

import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static io.floci.aws.services.apigateway.ExecuteApiFixture.FUNCTION;
import static io.floci.aws.services.apigateway.ExecuteApiFixture.KEY;
import static io.floci.aws.services.apigateway.ExecuteApiFixture.OWNER;
import static io.floci.aws.services.apigateway.ExecuteApiFixture.ROLE;
import static io.floci.aws.services.apigateway.ExecuteApiFixture.USER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What an integration keeps that invokes its Lambda function as the caller ({@code arn:aws:iam::*:user/*}): the
 * request's verified caller is asked for {@code lambda:InvokeFunction} on the qualified function that is then invoked,
 * on every request, with each kind of policy that applies to it.
 */
interface IntegrationCallerContract {
    String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\""
            + FUNCTION + "\"}}";

    /** The API the cases run against. */
    ExecuteApiFixture api();

    /** Points the integration at {@code function}. */
    void target(String function);

    /** Sets the credentials the integration invokes its function with. */
    void credentials(String credentials);

    /** Has the route itself ask for {@code execute-api:Invoke}. */
    void requireIam();

    @BeforeEach
    default void passTheCallerThrough() {
        credentials("arn:aws:iam::*:user/*");
        when(api().iam.resolveAccountId(KEY)).thenReturn(Optional.of(OWNER));
        when(api().iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new IamService.CallerArns(USER, USER)));
        callerHas(CallerContext.of(List.of(ALLOW)));
    }

    private void callerHas(CallerContext policies) {
        when(api().iam.resolveCallerContext(eq(KEY), any())).thenReturn(policies);
    }

    private void resourcePolicy(String function, String effect, String principal) {
        String policy = """
                {"Statement":{"Effect":"%s","Principal":{"AWS":"%s"},
                "Action":"lambda:InvokeFunction","Resource":"%s"}}""".formatted(effect, principal, function);
        String owner = function.contains("444455556666") ? "444455556666" : OWNER;
        when(api().provider.getResourcePolicies("lambda", function))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(policy, owner)));
    }

    private void invokedOnce(String function) {
        verify(api().lambda).invokeTarget(eq("us-east-1"), eq(function), any(byte[].class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "qualifier", "boundary", "session", "scp", "resource", "inactive",
            "expired", "removed", "changed-principal", "foreign-key", "unverified", "anonymous", "partition"})
    default void callerDenialStopsInvocation(String cause) {
        IamService iam = api().iam;
        String deny = ALLOW.replace("Allow", "Deny");
        switch (cause) {
            case "identity" -> callerHas(CallerContext.of(List.of()));
            case "qualifier" -> callerHas(CallerContext.of(List.of(ALLOW.replace(":live", ":other"))));
            case "boundary" -> callerHas(new CallerContext(List.of(ALLOW), null, deny));
            case "session" -> callerHas(new CallerContext(List.of(ALLOW), deny, null));
            case "scp" -> when(api().scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of(deny)));
            case "resource" -> resourcePolicy(FUNCTION, "Deny", USER);
            case "inactive" -> when(iam.isInactiveAccessKey(KEY)).thenReturn(true);
            case "expired" -> when(iam.isExpiredSession(eq(KEY), any())).thenReturn(true);
            case "removed" -> when(iam.resolveAccountId(KEY)).thenReturn(Optional.empty());
            case "changed-principal" -> when(iam.resolveCallerArns(KEY))
                    .thenReturn(Optional.of(new IamService.CallerArns(ROLE, ROLE)));
            case "foreign-key" -> when(iam.resolveAccountId(KEY)).thenReturn(Optional.of("444455556666"));
            case "unverified", "anonymous" -> api().signatureFails(ExecuteApiSigV4Authorizer.Failure.MISMATCH);
            case "partition" -> target(FUNCTION.replace("arn:aws:", "arn:aws-cn:"));
            default -> throw new AssertionError(cause);
        }
        assertEquals(500, api().invoke());
        verifyNoInteractions(api().lambda, api().direct);
    }

    // Catches: a passed-through caller's call read as one the caller sent. API Gateway makes it for the caller, so a
    // Deny on calls through a service refuses it and a Deny on direct calls does not.
    @ParameterizedTest
    @CsvSource({"true,500", "false,200"})
    default void aPassedThroughCallersCallIsOneMadeThroughAService(String viaService, int status) {
        callerHas(CallerContext.of(List.of(ALLOW, "{\"Statement\":{\"Effect\":\"Deny\","
                + "\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"*\","
                + "\"Condition\":{\"Bool\":{\"aws:ViaAWSService\":\"" + viaService + "\"}}}}")));

        assertEquals(status, api().invoke());
    }

    @Test
    default void verifiedIamRouteIdentityIsReusedWithoutSecondVerification() {
        requireIam();
        callerHas(CallerContext.of(List.of(ALLOW,
                "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}}")));
        assertEquals(200, api().invoke());
        verify(api().signature).authorize(any(), anyString(), any(), any(), any(), any());
        invokedOnce(FUNCTION);
    }

    @Test
    default void grantAndRevocationRecheckSameQualifiedTarget() {
        assertEquals(200, api().invoke());
        callerHas(CallerContext.of(List.of()));
        assertEquals(500, api().invoke());
        invokedOnce(FUNCTION);
    }

    @Test
    default void retargetDuringPolicyResolutionCannotChangeInvokedTarget() {
        when(api().iam.resolveCallerContext(eq(KEY), any())).thenAnswer(call -> {
            target("other:live");
            return CallerContext.of(List.of(ALLOW));
        });
        assertEquals(200, api().invoke());
        invokedOnce(FUNCTION);
    }

    @Test
    default void foreignTargetRequiresIdentityAndResourceGrant() {
        String foreign = FUNCTION.replace(OWNER, "444455556666");
        target(foreign);
        callerHas(CallerContext.of(List.of(ALLOW.replace(FUNCTION, foreign))));
        assertEquals(500, api().invoke());
        resourcePolicy(foreign, "Allow", USER);
        assertEquals(200, api().invoke());
        callerHas(CallerContext.of(List.of()));
        assertEquals(500, api().invoke());
        invokedOnce(foreign);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    default void actualSessionArnAndFullRolePathArePreserved(boolean attached) {
        String session = "arn:aws:sts::" + OWNER + ":assumed-role/integration/issued-session";
        api().signedBy(KEY, session);
        when(api().iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new IamService.CallerArns(
                session, ROLE, IamService.CallerArns.TYPE_ASSUMED_ROLE, "role:issued-session", null, attached)));
        callerHas(new CallerContext(List.of(ALLOW), null, attached ? ALLOW : null));
        String deny = """
                {"Statement":{"Effect":"Deny","NotPrincipal":{"AWS":["arn:aws:iam::%s:root","%s","%s"]},
                "Action":"lambda:InvokeFunction","Resource":"%s"}}""".formatted(OWNER, ROLE, session, FUNCTION);
        when(api().provider.getResourcePolicies("lambda", FUNCTION)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy(deny, OWNER)));
        assertEquals(attached ? 500 : 200, api().invoke());
    }

    @Test
    default void resourceGrantUsesIssuedSessionArnWithoutSynthesizingAnother() {
        String session = "arn:aws:sts::" + OWNER + ":assumed-role/integration/issued-session";
        api().signedBy(KEY, session);
        when(api().iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new IamService.CallerArns(session, ROLE)));
        callerHas(CallerContext.of(List.of()));
        resourcePolicy(FUNCTION, "Allow", session.replace("issued-session", "other-session"));
        assertEquals(500, api().invoke());
        resourcePolicy(FUNCTION, "Allow", session);
        assertEquals(200, api().invoke());
        invokedOnce(FUNCTION);
    }

    @Test
    default void localRootStillObeysCurrentResourceAndScpDenials() {
        String root = "arn:aws:iam::" + OWNER + ":root";
        api().signedBy("test", root);
        assertEquals(200, api().invoke());
        resourcePolicy(FUNCTION, "Deny", root);
        assertEquals(500, api().invoke());
        when(api().provider.getResourcePolicies("lambda", FUNCTION)).thenReturn(List.of());
        when(api().scps.effectiveScpLevels(OWNER))
                .thenReturn(List.of(List.of(ALLOW.replace("Allow", "Deny"))));
        assertEquals(500, api().invoke());
        when(api().scps.effectiveScpLevels(OWNER)).thenReturn(null);
        assertEquals(200, api().invoke());
        verify(api().lambda, times(2)).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
    }

    @Test
    default void disabledIamPreservesUnsignedCallerMode() {
        when(api().config.services().iam().enforcementEnabled()).thenReturn(false);
        api().signatureFails(ExecuteApiSigV4Authorizer.Failure.MISSING);
        assertEquals(200, api().invoke());
        verify(api().iam, never()).resolveAccountId(anyString());
    }

    @Test
    default void literalStarIsAnUnnamedRoleAndNotTheCallerPassthrough() {
        credentials("*");
        when(api().roles.authorizeWithoutSourceContext("apigateway", "*", "lambda:InvokeFunction", FUNCTION,
                OWNER, "aws")).thenReturn(Decision.DENY);
        assertEquals(500, api().invoke());
        verify(api().lambda, never()).invokeTarget(anyString(), anyString(), any(byte[].class), any());
        verifyNoInteractions(api().signature);
    }
}
