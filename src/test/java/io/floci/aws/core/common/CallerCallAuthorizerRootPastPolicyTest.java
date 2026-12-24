package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A call a service makes as its caller, as an API Gateway integration passing the caller's credentials through does,
 * meets a policy that denies everyone as the caller's own request does: the owner's root still calls the actions AWS
 * leaves it to replace the policy, and nothing else, except on a DSQL cluster, whose policy does not restrict it.
 */
class CallerCallAuthorizerRootPastPolicyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String BUCKET = "arn:aws:s3:::locked";
    private static final String CLUSTER = "arn:aws:dsql:us-east-1:000000000000:cluster/abc";
    private static final String ALLOWS_EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    private static final String DENIES_EVERYONE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"*","Resource":"*"}]}""";

    private final IamService iam = mock(IamService.class);
    private final ScpProvider scps = mock(ScpProvider.class);
    private CallerCallAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ResourcePolicyProvider provider = (scope, arn) ->
                List.of(new ResourcePolicyProvider.ResourcePolicy(DENIES_EVERYONE, ACCOUNT, false));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(ignored -> List.of(provider).iterator());
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(true);
        when(scpInstance.get()).thenReturn(scps);
        when(scps.effectiveScpLevels(any())).thenReturn(null);
        authorizer = new CallerCallAuthorizer(config, iam, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, scpInstance, Clock.systemUTC());
        signedBy("root-session", ACCOUNT, "root", ALLOWS_EVERYTHING);
        signedBy("user", ACCOUNT, "user/alice", ALLOWS_EVERYTHING);
        signedBy("other-root", OTHER_ACCOUNT, "root", ALLOWS_EVERYTHING);
    }

    @ParameterizedTest
    @CsvSource({
            "sqs:GetQueueUrl," + QUEUE, "sqs:GetQueueAttributes," + QUEUE, "sqs:SetQueueAttributes," + QUEUE,
            "s3:GetBucketPolicy," + BUCKET, "s3:PutBucketPolicy," + BUCKET, "s3:DeleteBucketPolicy," + BUCKET,
            "dsql:GetCluster," + CLUSTER, "dsql:DbConnectAdmin," + CLUSTER})
    void onlyTheOwnersRootCallsTheUnlockActionsPastThePolicy(String action, String resource) {
        assertEquals(Decision.ALLOW, decide("root-session", ACCOUNT, "root", action, resource));
        assertEquals(Decision.ALLOW, decide("test", ACCOUNT, "root", action, resource));
        assertEquals(Decision.DENY, decide("user", ACCOUNT, "user/alice", action, resource));
        assertEquals(Decision.DENY, decide("other-root", OTHER_ACCOUNT, "root", action, resource));
    }

    @ParameterizedTest
    @CsvSource({
            "sqs:SendMessage," + QUEUE, "sqs:ReceiveMessage," + QUEUE, "sqs:DeleteQueue," + QUEUE,
            "sqs:AddPermission," + QUEUE, "s3:ListBucket," + BUCKET, "s3:PutBucketAcl," + BUCKET,
            "s3:DeleteBucket," + BUCKET})
    void thePolicyRefusesTheOwnersRootEverythingElse(String action, String resource) {
        assertEquals(Decision.DENY, decide("root-session", ACCOUNT, "root", action, resource));
        assertEquals(Decision.DENY, decide("test", ACCOUNT, "root", action, resource));
    }

    @Test
    void aServiceControlPolicyAndTheSessionsOwnPoliciesStillRefuseAnUnlockAction() {
        signedBy("scoped-root", ACCOUNT, "root", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sqs:GetQueueUrl","Resource":"*"}]}""");
        assertEquals(Decision.ALLOW, decide("scoped-root", ACCOUNT, "root", "sqs:GetQueueUrl", QUEUE));
        assertEquals(Decision.DENY, decide("scoped-root", ACCOUNT, "root", "sqs:SetQueueAttributes", QUEUE));

        when(scps.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(ALLOWS_EVERYTHING, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"sqs:SetQueueAttributes",
                  "Resource":"*"}]}""")));
        assertEquals(Decision.DENY, decide("root-session", ACCOUNT, "root", "sqs:SetQueueAttributes", QUEUE));
        assertEquals(Decision.ALLOW, decide("root-session", ACCOUNT, "root", "sqs:GetQueueAttributes", QUEUE));
    }

    private void signedBy(String key, String account, String identity, String policy) {
        String arn = "arn:aws:iam::" + account + ":" + identity;
        when(iam.resolveAccountId(key)).thenReturn(Optional.of(account));
        when(iam.resolveCallerArns(key)).thenReturn(Optional.of(new IamService.CallerArns(arn, arn)));
        when(iam.resolveCallerContext(eq(key), any())).thenReturn(CallerContext.of(List.of(policy)));
    }

    private Decision decide(String key, String account, String identity, String action, String resource) {
        return authorizer.authorize(key, account, "arn:aws:iam::" + account + ":" + identity, action, resource,
                "aws", Map.of("aws:RequestedRegion", List.of("us-east-1")));
    }
}
