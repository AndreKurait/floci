package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.testing.NoResourceKeys;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A role ARN names its role only in the partition the role was created in and keeps: every role lookup by ARN, with
 * a real {@link IamService}, finds no role for the ARN of another partition, and the role for its own.
 */
class RoleArnPartitionTest {

    private static final String ACCOUNT = "111111111111";
    private static final String TRUSTS_EVENTBRIDGE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    private IamService iamService;
    private EmulatorConfig config;
    private ObjectMapper mapper;
    private IamPolicyEvaluator evaluator;
    private Instance<ScpProvider> scps;
    private String roleArn;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        iamService = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false, clock);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        mapper = JacksonConfig.jsonMapper();
        evaluator = new IamPolicyEvaluator(mapper);
        scps = mock(Instance.class);
        roleArn = iamService.createRole("admin", "/team/", TRUSTS_EVENTBRIDGE, null, 3600,
                Map.of("tier", "gold")).getArn();
        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/team/admin", roleArn);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws-cn", "aws-us-gov", "aws-iso", "aws-eusc"})
    void aRoleArnOfAnotherPartitionNamesNoRole(String partition) {
        IamRole role = iamService.findRole(ACCOUNT, "admin").orElseThrow();

        assertFalse(IamService.roleArnMatches(inPartition(partition), role));
        assertTrue(IamService.roleArnMatches(roleArn, role));
    }

    // Catches: a service's role check resolving the ARN of another partition to the stored role.
    @Test
    void aServiceRoleNamedInAnotherPartitionDoesNotExist() {
        ServiceRoleAuthorizer serviceRoles = new ServiceRoleAuthorizer(config, iamService, evaluator,
                new AssumeRolePolicyEvaluator(mapper, evaluator), NoResourceKeys.resolver());
        String ruleArn = "arn:aws:events:us-east-1:" + ACCOUNT + ":rule/orders";

        assertEquals("The role " + inPartition("aws-cn") + " does not exist.",
                serviceRoles.refusal(inPartition("aws-cn"), ACCOUNT, "events.amazonaws.com", ruleArn, List.of())
                        .orElseThrow());
        assertTrue(serviceRoles.refusal(roleArn, ACCOUNT, "events.amazonaws.com", ruleArn, List.of()).isEmpty());
    }

    // Catches: a role's request decided for the ARN of another partition with the stored role's policies.
    @Test
    @SuppressWarnings("unchecked")
    void aRolesRequestIsNotDecidedForItsNameInAnotherPartition() {
        RoleResourceAccessAuthorizer roleAccess = new RoleResourceAccessAuthorizer(iamService, evaluator,
                mock(Instance.class), scps, new ResourceArnBuilder(), mock(IamConditionContextResolver.class),
                new PassedRoleLookups(iamService, List.of()));

        assertTrue(roleAccess.role(inPartition("aws-cn")).isEmpty());
        assertTrue(roleAccess.role(roleArn).isPresent());
    }

    // Catches: the stored role's trust policy given as the resource policy of a role ARN of another partition.
    @Test
    void aRolesTrustPolicyIsNoResourcePolicyOfItsNameInAnotherPartition() {
        RoleTrustPolicyProvider trustPolicies = new RoleTrustPolicyProvider(iamService, mapper);

        List<ResourcePolicy> other = trustPolicies.getResourcePolicies("us-east-1", "sts:AssumeRole",
                inPartition("aws-cn"));
        List<ResourcePolicy> own = trustPolicies.getResourcePolicies("us-east-1", "sts:AssumeRole", roleArn);

        assertEquals(1, other.size());
        assertNull(other.getFirst().policyDocument());
        assertNotNull(own.getFirst().policyDocument());
    }

    // Catches: the stored role's tags read as the aws:ResourceTag keys of a role ARN of another partition.
    @Test
    @SuppressWarnings("unchecked")
    void aRolesTagsAreNotTheTagsOfItsNameInAnotherPartition() {
        Instance<IamService> iam = mock(Instance.class);
        when(iam.isUnsatisfied()).thenReturn(false);
        when(iam.get()).thenReturn(iamService);
        IamStoredResourceArns stored = new IamStoredResourceArns(mock(Instance.class), iam, mock(Instance.class),
                new RegionResolver("us-east-1", ACCOUNT));

        assertEquals(Map.of(), stored.storedTags(inPartition("aws-cn")));
        assertEquals(Map.of("tier", "gold"), stored.storedTags(roleArn));
    }

    // Catches: a Redshift role lookup resolving the ARN of another partition to the stored role.
    @Test
    void aRedshiftRoleNamedInAnotherPartitionIsNoRole() {
        assertTrue(RedshiftRoleAccess.findRole(inPartition("aws-cn"), iamService).isEmpty());
        assertTrue(RedshiftRoleAccess.findRole(roleArn, iamService).isPresent());
    }

    private String inPartition(String partition) {
        return "arn:" + partition + ":" + roleArn.substring("arn:aws:".length());
    }
}
