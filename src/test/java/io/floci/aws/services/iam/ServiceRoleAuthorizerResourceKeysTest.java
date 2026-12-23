package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.StoredResourceKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The actions a service needs of its role are decided with the condition keys their resource gives the same call made
 * directly, as the role's own request is: a Deny on a tag of the resource refuses the role, and an Allow on a tag
 * allows it only where the resource carries it.
 */
class ServiceRoleAuthorizerResourceKeysTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/service-role";
    private static final String SERVICE = "events.amazonaws.com";
    private static final String SOURCE = "arn:aws:events:" + REGION + ":" + ACCOUNT + ":rule/trigger";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    static Stream<Arguments> mappedServices() {
        return Stream.of(
                Arguments.of("sqs", "sqs:SendMessage", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":orders"),
                Arguments.of("sns", "sns:Publish", "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":orders"),
                Arguments.of("dynamodb", "dynamodb:PutItem",
                        "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/orders"));
    }

    @ParameterizedTest
    @MethodSource("mappedServices")
    void aDenyOnAResourceTagRefusesTheRoleForThatResource(String namespace, String action, String resource) {
        ServiceRoleAuthorizer authorizer = authorizer(
                List.of(allow(action), condition("Deny", action, "aws:ResourceTag/env", "prod")),
                StoredResourceKeys.tagged(namespace, resource, Map.of("env", "prod")));

        Optional<String> refusal = authorizer.refusal(ROLE, ACCOUNT, SERVICE, SOURCE,
                List.of(new Permission(action, resource)));

        assertEquals("The role " + ROLE + " is not authorized to perform " + action + " on " + resource + ".",
                refusal.orElseThrow());
    }

    @ParameterizedTest
    @MethodSource("mappedServices")
    void aDenyOnATagTheResourceDoesNotCarryLeavesTheRoleAllowed(String namespace, String action, String resource) {
        List<String> policies = List.of(allow(action), condition("Deny", action, "aws:ResourceTag/env", "prod"));

        assertEquals(Optional.empty(), authorizer(policies,
                StoredResourceKeys.tagged(namespace, resource, Map.of("env", "dev")))
                .refusal(ROLE, ACCOUNT, SERVICE, SOURCE, List.of(new Permission(action, resource))));
        assertEquals(Optional.empty(), authorizer(policies,
                StoredResourceKeys.tagged(namespace, resource, Map.of()))
                .refusal(ROLE, ACCOUNT, SERVICE, SOURCE, List.of(new Permission(action, resource))));
    }

    @ParameterizedTest
    @MethodSource("mappedServices")
    void anAllowOnAResourceTagAllowsTheRoleOnlyWhereTheResourceCarriesIt(String namespace, String action,
                                                                          String resource) {
        List<String> policies = List.of(condition("Allow", action, "aws:ResourceTag/env", "dev"));
        List<Permission> permissions = List.of(new Permission(action, resource));

        assertEquals(Optional.empty(), authorizer(policies,
                StoredResourceKeys.tagged(namespace, resource, Map.of("env", "dev")))
                .refusal(ROLE, ACCOUNT, SERVICE, SOURCE, permissions));
        assertTrue(authorizer(policies, StoredResourceKeys.tagged(namespace, resource, Map.of("env", "prod")))
                .refusal(ROLE, ACCOUNT, SERVICE, SOURCE, permissions).isPresent());
        assertTrue(authorizer(policies, StoredResourceKeys.tagged(namespace, resource, Map.of()))
                .refusal(ROLE, ACCOUNT, SERVICE, SOURCE, permissions).isPresent());
    }

    @Test
    void aResourceWhoseKeysCannotBeReadRefusesTheRole() {
        String action = "sqs:SendMessage";
        String queue = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":orders";
        ServiceRoleAuthorizer authorizer = authorizer(List.of(allow(action)), StoredResourceKeys.unreadable("sqs"));

        Optional<String> refusal = authorizer.refusal(ROLE, ACCOUNT, SERVICE, SOURCE,
                List.of(new Permission(action, queue)));

        assertTrue(refusal.orElseThrow().contains("is not authorized to perform " + action), refusal.toString());
    }

    @Test
    void aPermissionOnNoResourceIsDecidedByTheRolesPoliciesAlone() {
        String action = "sts:GetCallerIdentity";
        ServiceRoleAuthorizer authorizer = authorizer(List.of(allow(action)),
                StoredResourceKeys.unreadable("sqs"));

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, ACCOUNT, SERVICE, SOURCE,
                List.of(new Permission(action, "*"))));
    }

    /** A service-role authorizer over the role {@code policies} give and the resources {@code stores} hold. */
    private static ServiceRoleAuthorizer authorizer(List<String> policies, StoredResourceArns... stores) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        IamService iamService = mock(IamService.class);
        IamRole role = new IamRole("id", "service-role", "/", ROLE, TRUST);
        when(iamService.findRole(ACCOUNT, "service-role")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(policies));
        when(iamService.effectiveScpLevels(anyString())).thenReturn(null);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        return new ServiceRoleAuthorizer(config, iamService, evaluator,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator),
                StoredResourceKeys.resolver(ACCOUNT, REGION, stores));
    }

    private static String allow(String action) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*"}]}"""
                .formatted(action);
    }

    private static String condition(String effect, String action, String key, String value) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Action":"%s","Resource":"*",
                  "Condition":{"StringEquals":{"%s":"%s"}}}]}""".formatted(effect, action, key, value);
    }
}
