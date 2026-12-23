package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A function's execution role is checked on the queue an event source mapping reads with the keys the queue gives a
 * direct request to it ({@link RoleResourceAccessAuthorizer#resourceRefusal}), its tags as {@code aws:ResourceTag}
 * among them, as CreateEventSourceMapping checks the role: a role denied {@code sqs:ReceiveMessage} on queues tagged
 * {@code env=prod} cannot map a prod queue, and can map an untagged one.
 */
class RoleResourceAccessAuthorizerQueueTagTest {

    private static final String ACCOUNT = "111122223333";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/consumer";
    private static final String RECEIVE = "sqs:ReceiveMessage";
    private static final String PROD_QUEUE = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":orders-prod";
    private static final String UNTAGGED_QUEUE = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":orders-scratch";
    private static final String READS_EVERY_QUEUE_BUT_PROD = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"sqs:ReceiveMessage","Resource":"*"},
              {"Effect":"Deny","Action":"sqs:ReceiveMessage","Resource":"*",
               "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}]}""";

    @Test
    @SuppressWarnings("unchecked")
    void aRoleDeniedProdQueuesIsRefusedTheTaggedQueueAndAllowedTheUntaggedOne() {
        IamService iamService = mock(IamService.class);
        IamRole role = new IamRole();
        role.setArn(ROLE);
        role.setRoleId("AROAEXAMPLECONSUMER");
        when(iamService.findRole(ACCOUNT, "consumer")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(READS_EVERY_QUEUE_BUT_PROD)));
        ResourcePolicyProvider queuePolicies = mock(ResourcePolicyProvider.class);
        when(queuePolicies.getResourcePolicies(anyString(), anyString(), anyString())).thenReturn(List.of());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(queuePolicies).iterator());
        IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        when(conditionContext.withResourceContext(any(), eq(RECEIVE), eq(PROD_QUEUE)))
                .thenReturn(Map.of("aws:ResourceTag/env", List.of("prod")));
        RoleResourceAccessAuthorizer authorizer = new RoleResourceAccessAuthorizer(iamService,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), providers, new ResourceArnBuilder(),
                conditionContext, new PassedRoleLookups(iamService, List.of()));

        Optional<String> prod = authorizer.resourceRefusal(ROLE, RECEIVE, PROD_QUEUE, "us-east-1");
        assertThat(prod.isPresent(), equalTo(true));
        assertThat(prod.orElseThrow(), containsString("with an explicit deny"));
        assertThat(authorizer.resourceRefusal(ROLE, RECEIVE, UNTAGGED_QUEUE, "us-east-1"), equalTo(Optional.empty()));
    }
}
