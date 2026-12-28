package io.floci.aws.services.codepipeline;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.codepipeline.model.CodePipelinePipeline;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Who assumes the role a call is made as: CodePipeline the pipeline's and a rule's, the former an action's. */
class CodePipelineRoleAccessTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String PIPELINE = "arn:aws:codepipeline:eu-west-1:111122223333:release";
    private static final String PIPELINE_ROLE = "arn:aws:iam::111122223333:role/pipeline";
    private static final String OWN_ROLE = "arn:aws:iam::111122223333:role/own";
    private static final String CODEPIPELINE = "codepipeline.amazonaws.com";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
    private final RoleAssumptionAuthorizer assumptions = mock(RoleAssumptionAuthorizer.class);
    private final RoleResourceAccessAuthorizer calls = mock(RoleResourceAccessAuthorizer.class);
    private final CodePipelineRoleAccess access = new CodePipelineRoleAccess(config, roles, assumptions, calls,
            mock(IamConditionContextResolver.class), mock(IamService.class), mock(S3Service.class));
    private final CodePipelinePipeline pipeline = new CodePipelinePipeline();
    private final JsonNode request = mapper.readTree("{\"FunctionName\":\"check\"}");

    @BeforeEach
    void setUp() {
        pipeline.setAccountId(ACCOUNT);
        pipeline.setRegion(REGION);
        pipeline.setArn(PIPELINE);
        pipeline.setDeclaration(mapper.readTree("{\"roleArn\":\"" + PIPELINE_ROLE + "\"}"));
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
    }

    @Test
    void anActionNamingNoRoleCallsAsThePipelinesRole() {
        access.require(pipeline, mapper.readTree("{\"actionTypeId\":{},\"roleArn\":\"\"}"), "lambda:Invoke", request);

        verify(roles).refusal(PIPELINE_ROLE, ACCOUNT, CODEPIPELINE, PIPELINE, List.of());
        verifyNoInteractions(assumptions);
        verify(calls).requestRefusal(eq(PIPELINE_ROLE), eq("lambda:Invoke"), any(), eq("aws"), eq(REGION), eq(ACCOUNT));
    }

    @Test
    void anActionsRoleIsAssumedByThePipelinesRole() {
        access.require(pipeline, declared("actionTypeId"), "lambda:Invoke", request);

        verify(roles).refusal(PIPELINE_ROLE, ACCOUNT, CODEPIPELINE, PIPELINE, List.of());
        verify(assumptions).refusal(PIPELINE_ROLE, "sts:AssumeRole", OWN_ROLE, REGION, Map.of());
        verify(calls).requestRefusal(eq(OWN_ROLE), eq("lambda:Invoke"), any(), eq("aws"), eq(REGION), eq(ACCOUNT));
    }

    @Test
    void aRulesRoleIsAssumedByCodePipeline() {
        access.require(pipeline, declared("ruleTypeId"), "lambda:Invoke", request);

        verify(roles).refusal(OWN_ROLE, ACCOUNT, CODEPIPELINE, PIPELINE, List.of());
        verifyNoInteractions(assumptions);
        verify(calls).requestRefusal(eq(OWN_ROLE), eq("lambda:Invoke"), any(), eq("aws"), eq(REGION), eq(ACCOUNT));
    }

    @Test
    void anActionsRoleOfAnotherAccountCallsInItsOwnAccount() {
        String role = "arn:aws:iam::444455556666:role/own";

        access.require(pipeline, declared("actionTypeId", role), "lambda:Invoke", request);

        verify(assumptions).refusal(PIPELINE_ROLE, "sts:AssumeRole", role, REGION, Map.of());
        verify(calls).requestRefusal(eq(role), eq("lambda:Invoke"), any(), eq("aws"), eq(REGION), eq("444455556666"));
    }

    /** A pipeline role of another account than its pipeline's is none AWS takes, so it names no other account. */
    @ParameterizedTest
    @CsvSource({
            "111122223333, actionTypeId, arn:aws:iam::444455556666:role/own, 444455556666",
            "111122223333, actionTypeId, arn:aws:iam::111122223333:role/own, 111122223333",
            "111122223333, actionTypeId, own, 111122223333",
            "111122223333, actionTypeId, '', 111122223333",
            "111122223333, ruleTypeId, arn:aws:iam::444455556666:role/own, 111122223333",
            "444455556666, actionTypeId, arn:aws:iam::444455556666:role/own, 111122223333"})
    void onlyAnActionsRoleOfAnotherAccountNamesThatAccount(String pipelineRoleAccount, String type, String role,
                                                           String account) {
        pipeline.setDeclaration(mapper.readTree(
                "{\"roleArn\":\"arn:aws:iam::" + pipelineRoleAccount + ":role/pipeline\"}"));

        assertEquals(account, CodePipelineRoleAccess.accountOf(pipeline, declared(type, role)));
    }

    /** The roles are still assumed in the pipeline's Region. */
    @Test
    void anActionOfAnotherRegionCallsInThatRegion() {
        access.require(pipeline, declaredIn("us-west-2", "actionTypeId", "Invoke"), "lambda:Invoke", request);

        verify(assumptions).refusal(PIPELINE_ROLE, "sts:AssumeRole", OWN_ROLE, REGION, Map.of());
        verify(calls).requestRefusal(eq(OWN_ROLE), eq("lambda:Invoke"), any(), eq("aws"), eq("us-west-2"), eq(ACCOUNT));
    }

    @ParameterizedTest
    @CsvSource({
            "us-west-2, actionTypeId, Deploy, us-west-2",
            "us-west-2, ruleTypeId, Rule, us-west-2",
            "eu-west-1, actionTypeId, Deploy, eu-west-1",
            "'', actionTypeId, Deploy, eu-west-1",
            "us-west-2, actionTypeId, Source, eu-west-1",
            "us-west-2, actionTypeId, Approval, eu-west-1"})
    void anActionOrARuleNamesTheRegionOfItsCalls(String named, String type, String category, String region) {
        assertEquals(region, CodePipelineRoleAccess.regionOf(pipeline, declaredIn(named, type, category)));
    }

    /** The roles are of the pipeline's partition, and a policy names a resource by the partition it is in. */
    @ParameterizedTest
    @ValueSource(strings = {"cn-north-1", "us-gov-west-1", "US-WEST-2", "nowhere"})
    void anActionMakesNoCallOutsideThePipelinesPartition(String region) {
        AwsException refused = assertThrows(AwsException.class, () -> access.require(pipeline,
                declaredIn(region, "actionTypeId", "Invoke"), "lambda:Invoke", request));

        assertEquals("InvalidActionDeclarationException", refused.getErrorCode());
        verifyNoInteractions(calls);
    }

    @Test
    void aRoleThatMayNotBeAssumedMakesNoCall() {
        when(assumptions.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.of("not trusted"));

        AwsException refused = assertThrows(AwsException.class,
                () -> access.require(pipeline, declared("actionTypeId"), "lambda:Invoke", request));

        assertEquals("not trusted", refused.getMessage());
        assertTrue(CodePipelineRoleAccess.isRefusal(refused));
        verifyNoInteractions(calls);
    }

    @Test
    void nothingIsDecidedWithoutEnforcement() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        access.require(pipeline, declared("actionTypeId"), "lambda:Invoke", request);

        assertTrue(access.requireRead(pipeline, declared("actionTypeId"), "bucket", "key", null).isEmpty());
        verifyNoInteractions(roles, assumptions, calls);
    }

    private JsonNode declaredIn(String region, String type, String category) {
        return mapper.readTree("{\"" + type + "\":{\"category\":\"" + category + "\"},\"roleArn\":\"" + OWN_ROLE
                + "\",\"region\":\"" + region + "\"}");
    }

    private JsonNode declared(String type) {
        return declared(type, OWN_ROLE);
    }

    private JsonNode declared(String type, String role) {
        return mapper.readTree("{\"" + type + "\":{},\"roleArn\":\"" + role + "\"}");
    }
}
