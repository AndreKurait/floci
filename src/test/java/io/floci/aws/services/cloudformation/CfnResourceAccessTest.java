package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks.Check;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.Basis;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.CheckDecision;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Who a stack operation's requests are decided for, and with which keys. */
class CfnResourceAccessTest {

    private static final String ACCOUNT = "123456789012";
    private static final Map<String, String> FORM = Map.of("RoleName", "app");
    private static final Check CHECK = new Check("iam:DeleteRole", "arn:aws:iam::" + ACCOUNT + ":role/app", Map.of());

    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final GetStackOutputRoleAuthorizer callers = mock(GetStackOutputRoleAuthorizer.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final CfnResourceAccess access = new CfnResourceAccess(enforcement, callers, roleAccess, regions);
    private final Caller.Session caller = new Caller.Session(CallerContext.of(List.of()),
            CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":user/deployer", ACCOUNT));

    @BeforeEach
    void enforce() {
        when(enforcement.enforces()).thenReturn(true);
        when(regions.getPartition()).thenReturn("aws");
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(callers.reader(ACCOUNT, "aws")).thenReturn(Optional.of(caller));
        when(callers.reader(ACCOUNT, "aws-cn")).thenReturn(Optional.of(caller));
        when(roleAccess.requestRefusalAs(anyString(), any(), anyString(), anyString(), anyString(), any(),
                any())).thenReturn(Optional.empty());
    }

    @Test
    void nothingIsDecidedWithEnforcementOff() {
        when(enforcement.enforces()).thenReturn(false);

        access.requireIam("iam:DeleteRole", FORM);

        verifyNoInteractions(callers, roleAccess);
    }

    @Test
    void anOperationNobodyIsKnownForIsRefused() {
        when(callers.reader(ACCOUNT, "aws")).thenReturn(Optional.empty());
        letTheRequestBeDecided();

        AwsException refused = assertThrows(AwsException.class, () -> access.requireIam("iam:DeleteRole", FORM));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals("The request names no caller.", refused.getMessage());
    }

    /** What reader answers for an identity known by name alone decides nothing, so it is none. */
    @Test
    void aCallerWithoutPoliciesIsRefused() {
        when(callers.reader(ACCOUNT, "aws")).thenReturn(Optional.of(new Caller.Session(null, caller.session())));

        assertThrows(AwsException.class, () -> access.requireIam("iam:DeleteRole", FORM));
    }

    @Test
    void anInstanceWithoutAnExecutionRoleIsRefusedAsAccessDenied() {
        when(callers.reader(ACCOUNT, "aws"))
                .thenThrow(new AwsException("AccessDeniedException", "CloudFormation cannot assume it", 400));

        AwsException refused = assertThrows(AwsException.class, () -> access.requireIam("iam:DeleteRole", FORM));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("CloudFormation cannot assume it", refused.getMessage());
    }

    @Test
    void aRefusalIsAccessDeniedWithItsReason() {
        when(roleAccess.requestRefusalAs(eq("iam:DeleteRole"), any(), anyString(), anyString(), anyString(), any(),
                any())).thenReturn(Optional.of("no identity-based policy allows it"));

        AwsException refused = assertThrows(AwsException.class, () -> access.requireIam("iam:DeleteRole", FORM));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals("no identity-based policy allows it", refused.getMessage());
    }

    /** The Region a service with one endpoint in the partition is called in is that endpoint's. */
    @ParameterizedTest
    @CsvSource({"route53:ChangeResourceRecordSets, eu-west-1, us-east-1",
            "route53:ChangeResourceRecordSets, cn-north-1, cn-northwest-1", "dynamodb:UpdateTable, eu-west-1, eu-west-1",
            "s3:PutBucketPolicy, eu-west-1, eu-west-1"})
    void aGlobalServiceIsAskedInTheRegionOfItsEndpoint(String operation, String stackRegion, String region) {
        access.require(operation, JacksonConfig.jsonMapper().createObjectNode(), stackRegion);

        verify(roleAccess).requestRefusalAs(eq(operation), any(), anyString(), eq(region), eq(ACCOUNT), any(),
                any());
    }

    @ParameterizedTest
    @CsvSource({"aws, us-east-1", "aws-cn, cn-northwest-1"})
    void iamIsAskedInItsPartitionsGlobalRegion(String partition, String region) {
        when(regions.getPartition()).thenReturn(partition);
        letTheRequestBeDecided();
        when(roleAccess.sessionRefusal(any(), any(), anyString(), anyString(), anyString(), anyMap(), any()))
                .thenReturn(Optional.empty());

        access.requireIam("iam:DeleteRole", FORM);

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(roleAccess).requestRefusalAs(eq("iam:DeleteRole"), request.capture(), eq(partition), eq(region),
                eq(ACCOUNT), any(), any());
        assertEquals(FORM, request.getValue().form());
        verify(roleAccess).sessionRefusal(eq(caller.policies()), eq(caller.session()), eq(CHECK.action()),
                eq(CHECK.resource()), eq(region), anyMap(), isNull());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theCallersOwnRequestAloneIsOneCloudFormationForwards(boolean forwards) {
        when(callers.forwardsCaller()).thenReturn(forwards);
        letTheRequestBeDecided();
        ArgumentCaptor<Map<String, List<String>>> keys = ArgumentCaptor.captor();
        when(roleAccess.sessionRefusal(any(), any(), anyString(), anyString(), anyString(), keys.capture(), any()))
                .thenReturn(Optional.empty());

        access.requireIam("iam:DeleteRole", FORM);

        assertEquals(List.of("app"), keys.getValue().get("iam:ResourceTag/name"));
        assertEquals(forwards ? List.of("cloudformation.amazonaws.com") : null, keys.getValue().get("aws:CalledVia"));
        assertEquals(forwards ? List.of("true") : null, keys.getValue().get("aws:ViaAWSService"));
    }

    /**
     * CloudFormation makes the request for the caller of the operation, and an execution role makes it itself. Cloud
     * Control makes it for the caller too, but what {@code aws:CalledVia} names there is not known, so an Allow that
     * depends on it does not hold and a Deny does.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Allow | \"ForAnyValue:StringEquals\": {\"aws:CalledVia\": \"cloudformation.amazonaws.com\"} | true | false | false",
            "Allow | \"StringEquals\": {\"aws:CalledViaLast\": \"cloudformation.amazonaws.com\"}         | true | false | false",
            "Deny  | \"ForAnyValue:StringEquals\": {\"aws:CalledVia\": \"cloudformation.amazonaws.com\"} | false | true | false",
            "Allow | \"Bool\": {\"aws:ViaAWSService\": \"true\"}                                         | true | false | true",
            "Allow | \"Bool\": {\"aws:ViaAWSService\": \"false\"}                                        | false | true | false"})
    void aRoleIsPassedByWhoMakesTheRequest(String effect, String condition, boolean caller, boolean executionRole,
                                           boolean throughCloudControl) {
        String always = "Deny".equals(effect) ? "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}," : "";
        CfnResourceAccess decides = CfnResourceAccesses.enforcing("""
                {"Statement": [%s{"Effect": "%s", "Action": "iam:PassRole", "Resource": "*", "Condition": {%s}}]}"""
                .formatted(always, effect, condition));
        ExecutionIdentity identity = new ExecutionIdentity(this.caller.session(), CallerContext.of(List.of()), true);

        assertEquals(caller, passes(decides, identity));
        assertEquals(executionRole, passes(decides, new ExecutionIdentity(this.caller.session(),
                CallerContext.of(List.of()), true, Basis.EXECUTION_ROLE)));
        assertEquals(throughCloudControl, passes(decides, identity.throughCloudControl()));
    }

    private static boolean passes(CfnResourceAccess access, ExecutionIdentity identity) {
        JsonNode body = JacksonConfig.jsonMapper().readTree(
                "{\"MonitoringRoleArn\":\"arn:aws:iam::" + CfnResourceAccesses.ACCOUNT + ":role/metrics\"}");
        return CloudFormationExecutionScope.call(identity, () -> {
            List<Check> roles = access.passedRoles("rds:CreateDBInstance", body, "us-east-1");
            assertEquals(1, roles.size());
            try {
                access.requirePassedRoles("rds:CreateDBInstance", body, "us-east-1", roles);
                return true;
            } catch (AwsException refused) {
                assertEquals("AccessDenied", refused.getErrorCode());
                return false;
            }
        });
    }

    /** The caller may read one layer version and nothing else that creating a function needs. */
    @ParameterizedTest
    @CsvSource({"allowed, true", "other, false"})
    void oneActionOfARequestIsRequiredOnEachResourceItNames(String second, boolean allowed) {
        String layers = "arn:aws:lambda:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":layer:";
        CfnResourceAccess decides = CfnResourceAccesses.enforcing("""
                {"Statement": [{"Effect": "Allow", "Action": "lambda:GetLayerVersion", "Resource": "%sallowed:*"}]}"""
                .formatted(layers));
        JsonNode body = JacksonConfig.jsonMapper().readTree("""
                {"FunctionName": "fn", "Layers": ["%sallowed:1", "%s%s:2"]}""".formatted(layers, layers, second));
        ExecutionIdentity identity = new ExecutionIdentity(caller.session(), CallerContext.of(List.of()), true);
        Executable required = () -> CloudFormationExecutionScope.run(identity, () -> decides.requireAction(
                "lambda:GetLayerVersion", "lambda:CreateFunction", body, "us-east-1"));

        if (allowed) {
            assertDoesNotThrow(required);
            return;
        }
        AwsException refused = assertThrows(AwsException.class, required);
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("lambda:GetLayerVersion on resource: " + layers + "other:2"),
                refused.getMessage());
    }

    /** Has the authorizer decide one check of the request, as the real one does. */
    private void letTheRequestBeDecided() {
        when(roleAccess.requestRefusalAs(anyString(), any(), anyString(), anyString(), anyString(), any(),
                any())).thenAnswer(call -> call.getArgument(5, CheckDecision.class)
                        .refusal(CHECK, Map.of("iam:ResourceTag/name", List.of("app"))));
    }
}
