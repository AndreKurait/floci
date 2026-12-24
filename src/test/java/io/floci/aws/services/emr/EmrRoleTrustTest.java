package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EmrRoleTrustTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-1";
    private static final String INSTANCE_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/emr-ec2";
    private static final String RUNTIME_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/runtime";
    private static final String EC2 = "{\"Service\":\"ec2.amazonaws.com\"}";
    private static final String THE_INSTANCE_ROLE = "{\"AWS\":\"" + INSTANCE_ROLE + "\"}";
    private static final String THE_ACCOUNT = "{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"}";
    private static final String MAY_ASSUME = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\","
            + "\"Resource\":\"" + RUNTIME_ROLE + "\"}]}";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final IamService iam = mock(IamService.class);
    private final IamRole instanceRole = new IamRole("AROAEC2", "emr-ec2", "/", INSTANCE_ROLE, trust(EC2, "{}"));
    private final IamRole runtimeRole = new IamRole("AROARUNTIME", "runtime", "/", RUNTIME_ROLE,
            trust(THE_INSTANCE_ROLE, "{}"));
    private EmrRoleTrust roleTrust;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(iam.findRole(ACCOUNT, "emr-ec2")).thenReturn(Optional.of(instanceRole));
        when(iam.findRole(ACCOUNT, "runtime")).thenReturn(Optional.of(runtimeRole));
        instancePolicies();
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.<ResourcePolicyProvider>of().iterator());
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        AssumeRolePolicyEvaluator trusts = new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator);
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iam, evaluator, providers,
                new ResourceArnBuilder(), conditions, new PassedRoleLookups(iam, List.of()));
        roleTrust = new EmrRoleTrust(config, new ServiceRoleAuthorizer(config, iam, trusts, access),
                new RoleAssumptionAuthorizer(iam, evaluator, trusts, access));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        "{\"StringEquals\":{\"aws:SourceAccount\":\"" + ACCOUNT + "\"}}",
        "{\"ArnLike\":{\"aws:SourceArn\":\"arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/*\"}}"})
    void anInstanceProfilesRoleThatTrustsEc2IsNotRefused(String condition) {
        instanceRole.setAssumeRolePolicyDocument(trust(EC2, condition));

        assertDoesNotThrow(() -> roleTrust.requireInstanceRole(INSTANCE_ROLE, ACCOUNT, REGION));
        assertDoesNotThrow(() -> roleTrust.requireAssumable(INSTANCE_ROLE, INSTANCE_ROLE, ACCOUNT, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticmapreduce.amazonaws.com", "lambda.amazonaws.com"})
    void anInstanceProfilesRoleThatDoesNotTrustEc2IsRefused(String service) {
        instanceRole.setAssumeRolePolicyDocument(trust("{\"Service\":\"" + service + "\"}", "{}"));

        String refused = "The role " + INSTANCE_ROLE + " does not trust ec2.amazonaws.com.";
        assertEquals(refused, refusal(() -> roleTrust.requireInstanceRole(INSTANCE_ROLE, ACCOUNT, REGION)));
        assertEquals(refused, refusal(() -> roleTrust.requireAssumable(INSTANCE_ROLE, INSTANCE_ROLE, ACCOUNT,
                REGION)));
        // Without credentials of its own the cluster assumes no runtime role either.
        assertEquals(refused, refusal(() -> roleTrust.requireAssumable(RUNTIME_ROLE, INSTANCE_ROLE, ACCOUNT, REGION)));
    }

    @Test
    void anotherAccountsConditionRefusesAnInstanceProfilesRole() {
        instanceRole.setAssumeRolePolicyDocument(trust(EC2,
                "{\"StringEquals\":{\"aws:SourceAccount\":\"444455556666\"}}"));

        assertEquals("The role " + INSTANCE_ROLE + " does not trust ec2.amazonaws.com.",
                refusal(() -> roleTrust.requireInstanceRole(INSTANCE_ROLE, ACCOUNT, REGION)));
    }

    // The name of a profile IAM holds no role for, which stands for its role.
    @Test
    void aProfilesNameNamesNoRole() {
        assertEquals("The role EMR_EC2_DefaultRole does not exist.",
                refusal(() -> roleTrust.requireInstanceRole("EMR_EC2_DefaultRole", ACCOUNT, REGION)));
    }

    @Test
    void aRuntimeRoleThatTrustsTheInstanceProfilesRoleIsNotRefused() {
        assertDoesNotThrow(() -> roleTrust.requireAssumable(RUNTIME_ROLE, INSTANCE_ROLE, ACCOUNT, REGION));
    }

    // EMR's own principal is not who assumes a runtime role, and Floci gives no security configuration an ExternalId.
    @ParameterizedTest
    @ValueSource(strings = {
        "{\"Service\":\"elasticmapreduce.amazonaws.com\"}|{}",
        "{\"Service\":\"ec2.amazonaws.com\"}|{}",
        "{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":role/other\"}|{}",
        "{\"AWS\":\"" + INSTANCE_ROLE + "\"}|{\"StringEquals\":{\"sts:ExternalId\":\"external\"}}"
    })
    void aRuntimeRoleThatDoesNotTrustTheInstanceProfilesRoleIsRefused(String trusted) {
        instancePolicies(MAY_ASSUME);
        runtimeRole.setAssumeRolePolicyDocument(trust(trusted.substring(0, trusted.indexOf('|')),
                trusted.substring(trusted.indexOf('|') + 1)));

        String refused = refusal(() -> roleTrust.requireAssumable(RUNTIME_ROLE, INSTANCE_ROLE, ACCOUNT, REGION));

        assertTrue(refused.endsWith("is not authorized to perform: sts:AssumeRole on resource: " + RUNTIME_ROLE
                + " because no role trust policy allows the sts:AssumeRole action"), refused);
    }

    @Test
    void aRuntimeRoleThatTrustsTheAccountNeedsTheInstanceProfilesRolesOwnGrant() {
        runtimeRole.setAssumeRolePolicyDocument(trust(THE_ACCOUNT, "{}"));
        assertTrue(refusal(() -> roleTrust.requireAssumable(RUNTIME_ROLE, INSTANCE_ROLE, ACCOUNT, REGION))
                .contains("sts:AssumeRole"));

        instancePolicies(MAY_ASSUME);

        assertDoesNotThrow(() -> roleTrust.requireAssumable(RUNTIME_ROLE, INSTANCE_ROLE, ACCOUNT, REGION));
    }

    @Test
    void aClusterWithNoInstanceProfileAssumesNoRuntimeRole() {
        assertEquals("The cluster has no EC2 instance profile whose role could assume " + RUNTIME_ROLE + ".",
                refusal(() -> roleTrust.requireAssumable(RUNTIME_ROLE, null, ACCOUNT, REGION)));
        // What runs on it as no role gets no session, so there is nothing to refuse.
        assertDoesNotThrow(() -> roleTrust.requireAssumable(null, null, ACCOUNT, REGION));
        assertDoesNotThrow(() -> roleTrust.requireInstanceRole(null, ACCOUNT, REGION));
    }

    @Test
    void nothingIsRefusedWithEnforcementOff() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        instanceRole.setAssumeRolePolicyDocument("{}");
        runtimeRole.setAssumeRolePolicyDocument("{}");

        assertDoesNotThrow(() -> roleTrust.requireInstanceRole("EMR_EC2_DefaultRole", ACCOUNT, REGION));
        assertDoesNotThrow(() -> roleTrust.requireInstanceRole(INSTANCE_ROLE, ACCOUNT, REGION));
        assertDoesNotThrow(() -> roleTrust.requireAssumable(RUNTIME_ROLE, INSTANCE_ROLE, ACCOUNT, REGION));
        assertDoesNotThrow(() -> roleTrust.requireAssumable(RUNTIME_ROLE, null, ACCOUNT, REGION));
    }

    private void instancePolicies(String... documents) {
        when(iam.resolvePrincipalContext(INSTANCE_ROLE)).thenReturn(CallerContext.of(List.of(documents)));
    }

    private static String refusal(Runnable asked) {
        return assertThrows(IllegalArgumentException.class, asked::run).getMessage();
    }

    // Without its Condition where that is empty, which is no valid one.
    private static String trust(String principal, String condition) {
        return "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal + ",\"Action\":\"sts:AssumeRole\""
                + ("{}".equals(condition) ? "" : ",\"Condition\":" + condition) + "}]}";
    }
}
