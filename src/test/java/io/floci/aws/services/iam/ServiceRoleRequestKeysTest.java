package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.ServiceRoleAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A trust condition on a key the service's assume request carries, such as a Pod Identity session tag. */
class ServiceRoleRequestKeysTest {

    private static final String ACCOUNT = "111122223333";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/app-role";
    private static final String PODS = "pods.eks.amazonaws.com";
    private static final String NAMESPACE_KEY = "aws:RequestTag/kubernetes-namespace";

    private final IamService iam = mock(IamService.class);
    private ServiceRoleAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        authorizer = ServiceRoleAuthorizers.over(config, iam);
        when(iam.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of()));
    }

    @Test
    void aRoleTrustingTheServiceWithoutConditionsIsAssumable() {
        role("""
                {"Statement":[{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                "Action":["sts:AssumeRole","sts:TagSession"]}]}
                """);

        assertTrue(refusal(PODS, Map.of()).isEmpty());
        assertEquals("The role " + ROLE_ARN + " does not trust ecs-tasks.amazonaws.com.",
                refusal("ecs-tasks.amazonaws.com", Map.of()).orElseThrow());
    }

    @Test
    void aConditionOnARequestKeyReadsTheKeysTheServiceSends() {
        role("""
                {"Statement":[{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                "Action":["sts:AssumeRole","sts:TagSession"],
                "Condition":{"StringEquals":{"aws:RequestTag/kubernetes-namespace":"workloads"}}}]}
                """);

        assertTrue(refusal(PODS, Map.of(NAMESPACE_KEY, List.of("workloads"))).isEmpty());
        assertTrue(refusal(PODS, Map.of(NAMESPACE_KEY, List.of("other"))).isPresent());
        // A key the service does not send is absent, so the condition does not match.
        assertTrue(refusal(PODS, Map.of()).isPresent());
        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT, PODS, null, List.of()).isPresent());
    }

    @Test
    void aDenyOnARequestKeyStillRefuses() {
        role("""
                {"Statement":[{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                "Action":["sts:AssumeRole","sts:TagSession"]},
                {"Effect":"Deny","Principal":{"Service":"pods.eks.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"aws:RequestTag/kubernetes-namespace":"blocked"}}}]}
                """);

        assertTrue(refusal(PODS, Map.of(NAMESPACE_KEY, List.of("workloads"))).isEmpty());
        assertTrue(refusal(PODS, Map.of(NAMESPACE_KEY, List.of("blocked"))).isPresent());
    }

    // Catches: session tags sent to a role whose trust policy does not let the service pass any.
    @Test
    void sessionTagsNeedTagSessionInTheTrustPolicy() {
        Map<String, List<String>> tags = Map.of(NAMESPACE_KEY, List.of("workloads"));
        role("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                "Action":"sts:AssumeRole"}}
                """);
        assertTrue(refusal(PODS, tags).isPresent());
        assertTrue(refusal(PODS, Map.of()).isEmpty(), "without session tags");
        assertTrue(refusal(PODS, Map.of("sts:ExternalId", List.of("id"))).isEmpty(), "with another key");

        role("""
                {"Statement":[{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                "Action":["sts:AssumeRole","sts:TagSession"]},
                {"Effect":"Deny","Principal":{"Service":"pods.eks.amazonaws.com"},"Action":"sts:TagSession",
                "Condition":{"StringEquals":{"aws:RequestTag/kubernetes-namespace":"blocked"}}}]}
                """);
        assertTrue(refusal(PODS, tags).isEmpty());
        assertTrue(refusal(PODS, Map.of(NAMESPACE_KEY, List.of("blocked"))).isPresent());
    }

    @Test
    void theRolesOwnTagsStillApplyBesideTheRequestKeys() {
        IamRole role = role("""
                {"Statement":[{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                "Action":["sts:AssumeRole","sts:TagSession"],
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"payments",
                "aws:RequestTag/kubernetes-namespace":"workloads"}}}]}
                """);
        Map<String, List<String>> keys = Map.of(NAMESPACE_KEY, List.of("workloads"));

        assertTrue(refusal(PODS, keys).isPresent());
        role.setTags(Map.of("team", "payments"));
        assertTrue(refusal(PODS, keys).isEmpty());
        role.setTags(Map.of("team", "other"));
        assertTrue(refusal(PODS, keys).isPresent());
    }

    @Test
    void aRoleOfAnotherAccountIsRefusedWhateverItsTrust() {
        role("""
                {"Statement":[{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                "Action":["sts:AssumeRole","sts:TagSession"]}]}
                """);

        assertEquals("The role " + ROLE_ARN + " belongs to another account.",
                authorizer.refusalWithRequestKeys(ROLE_ARN, "999999999999", PODS, null, null, Map.of(), List.of())
                        .orElseThrow());
    }

    private Optional<String> refusal(String principal, Map<String, List<String>> keys) {
        return authorizer.refusalWithRequestKeys(ROLE_ARN, ACCOUNT, principal, null, null, keys, List.of());
    }

    private IamRole role(String trust) {
        IamRole role = new IamRole("AROAAPP", "app-role", "/", ROLE_ARN, trust);
        when(iam.findRole(ACCOUNT, "app-role")).thenReturn(Optional.of(role));
        return role;
    }
}
