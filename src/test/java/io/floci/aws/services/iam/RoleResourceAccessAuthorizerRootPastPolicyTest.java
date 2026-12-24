package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A request a service makes for its caller, as CloudFormation does for who creates a stack, meets a resource policy
 * that denies everyone as the caller's own request does: the owner's root still calls the actions AWS leaves it to
 * replace the policy, and every action on a DSQL cluster, whose policy does not restrict it.
 */
class RoleResourceAccessAuthorizerRootPastPolicyTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":orders";
    private static final String BUCKET = "arn:aws:s3:::locked";
    private static final String CLUSTER = "arn:aws:dsql:us-east-1:" + ACCOUNT + ":cluster/abc";
    private static final String ALLOWS_EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    private static final String DENIES_EVERYONE = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Principal":"*","Action":"*","Resource":"*"}]}""";
    private static final String DENIES_EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"*","Resource":"*"}]}""";

    private IamService iamService;
    private RoleResourceAccessAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        iamService = mock(IamService.class);
        ResourcePolicyProvider policies = mock(ResourcePolicyProvider.class);
        when(policies.getResourcePolicies(anyString(), anyString(), anyString()))
                .thenReturn(List.of(new ResourcePolicy(DENIES_EVERYONE, ACCOUNT, false)));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(policies).iterator());
        IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        authorizer = new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, new ResourceArnBuilder(), conditionContext, new PassedRoleLookups(iamService, List.of()));
    }

    @ParameterizedTest
    @CsvSource({
            "sqs:GetQueueAttributes," + QUEUE, "sqs:SetQueueAttributes," + QUEUE,
            "s3:GetBucketPolicy," + BUCKET, "s3:DeleteBucketPolicy," + BUCKET,
            "dsql:GetCluster," + CLUSTER, "dsql:DeleteCluster," + CLUSTER})
    void onlyTheOwnersRootIsPastThePolicy(String action, String resource) {
        assertThat(refusal(root(ACCOUNT), action, resource), equalTo(Optional.empty()));
        assertThat(refusal(user(), action, resource).orElse(""),
                containsString("with an explicit deny in a resource-based policy"));
        assertThat(refusal(root(OTHER_ACCOUNT), action, resource).orElse(""),
                containsString("with an explicit deny in a resource-based policy"));
    }

    @ParameterizedTest
    @CsvSource({"sqs:SendMessage," + QUEUE, "sqs:DeleteQueue," + QUEUE, "s3:DeleteBucket," + BUCKET})
    void thePolicyRefusesTheOwnersRootEveryOtherAction(String action, String resource) {
        assertThat(refusal(root(ACCOUNT), action, resource).orElse(""),
                containsString("with an explicit deny in a resource-based policy"));
    }

    @Test
    void aServiceControlPolicyStillRefusesTheOwnersRoot() {
        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(DENIES_EVERYTHING)));

        assertThat(refusal(root(ACCOUNT), "dsql:GetCluster", CLUSTER).orElse(""),
                containsString("with an explicit deny in a service control policy"));
        assertThat(refusal(root(ACCOUNT), "sqs:SetQueueAttributes", QUEUE).orElse(""),
                containsString("with an explicit deny in a service control policy"));
    }

    private Optional<String> refusal(CallerArns caller, String action, String resource) {
        return authorizer.sessionRefusal(CallerContext.of(List.of(ALLOWS_EVERYTHING)), caller, action, resource,
                "us-east-1", Map.of(), null);
    }

    private static CallerArns root(String account) {
        return CallerArns.accountRoot("arn:aws:iam::" + account + ":root", account);
    }

    private static CallerArns user() {
        return new CallerArns("arn:aws:iam::" + ACCOUNT + ":user/alice", "arn:aws:iam::" + ACCOUNT + ":user/alice",
                CallerArns.TYPE_USER, "AIDAEXAMPLE", "alice");
    }
}
