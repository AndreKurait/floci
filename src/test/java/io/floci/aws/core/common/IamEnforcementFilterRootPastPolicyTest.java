package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The root of the account that owns a queue or a bucket calls the actions AWS leaves it for past a resource policy that
 * denies everyone ({@code GetQueueUrl}, {@code GetQueueAttributes} and {@code SetQueueAttributes} on the queue,
 * {@code GetBucketPolicy}, {@code PutBucketPolicy} and {@code DeleteBucketPolicy} on the bucket), and every action on
 * a DSQL cluster, whose policy does not restrict it. Only that policy is set aside: a service control policy and the
 * policy of a VPC endpoint still refuse it, and every other action and caller is still refused by the policy. Each
 * case is asked of the three ways a request's caller is decided: the request itself, a signed caller a handler checks,
 * and a second resource a handler authorizes. The decisions are the real evaluator's.
 */
class IamEnforcementFilterRootPastPolicyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String USER_KEY = "AKIAUSER";
    private static final String USER_ARN = "arn:aws:iam::000000000000:user/alice";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String BUCKET = "arn:aws:s3:::locked";
    private static final String CLUSTER = "arn:aws:dsql:us-east-1:000000000000:cluster/abc";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String ALLOWS_EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    private static final String QUEUE_DENIES_EVERYONE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"sqs:*",
              "Resource":"arn:aws:sqs:us-east-1:000000000000:orders"}]}""";
    private static final String BUCKET_DENIES_EVERYONE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:*",
              "Resource":["arn:aws:s3:::locked","arn:aws:s3:::locked/*"]}]}""";
    private static final String CLUSTER_DENIES_EVERYONE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"dsql:*",
              "Resource":"*"}]}""";
    private static final String KEY_POLICY_SILENT_ON_THE_ROOT = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"AWS":"arn:aws:iam::000000000000:user/alice"},"Action":"kms:*","Resource":"*"}]}""";
    private static final String ENDPOINT_ALLOWS_ONLY_SENDING_AND_READING_OBJECTS = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":["sqs:SendMessage","s3:GetObject"],
              "Resource":"*"}]}""";
    private static final String ENDPOINT_ALLOWS_EVERYTHING = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"}]}""";

    /** The three ways a request's caller is decided. */
    private enum Entry { REQUEST, SIGNED_CALLER, ADDITIONAL_RESOURCE }

    private AccountResolver accountResolver;
    private IamActionRegistry actionRegistry;
    private IamService iamService;
    private ResourceArnBuilder arnBuilder;
    private RequestEndpoints requestEndpoints;
    private IamEnforcementFilter filter;
    private RequestConnection routedOn;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.partitions()).thenReturn(mock(EmulatorConfig.PartitionsConfig.class));
        when(config.services()).thenReturn(services);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        accountResolver = mock(AccountResolver.class);
        iamService = mock(IamService.class);
        when(iamService.effectiveScpLevels(anyString())).thenReturn(null);
        when(iamService.resolveCallerContext(eq(USER_KEY), any()))
                .thenReturn(CallerContext.of(List.of(ALLOWS_EVERYTHING)));
        when(iamService.isKnownAccessKey(USER_KEY)).thenReturn(true);
        when(accountResolver.extractAccessKeyId(anyString())).thenAnswer(call -> keyOf(call.getArgument(0)));
        when(accountResolver.resolve(anyString())).thenAnswer(call -> {
            String key = keyOf(call.getArgument(0));
            return AccountResolver.isAccountId(key) ? key : ACCOUNT;
        });
        when(iamService.resolveCallerArns(USER_KEY)).thenReturn(Optional.of(new IamService.CallerArns(USER_ARN,
                USER_ARN)));
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        requestContext.setServedScopes(Set.of("sqs", "s3", "kms", "dsql"));
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(call -> call.getArgument(0));
        routedOn = null;
        requestEndpoints = mock(RequestEndpoints.class);
        when(requestEndpoints.route(any(), anyString(), anyString())).thenAnswer(call ->
                routedOn == null ? call.getArgument(0) : routedOn);
        actionRegistry = mock(IamActionRegistry.class);
        when(actionRegistry.operationForRoute(any(), any(), any())).thenAnswer(call -> call.getArgument(1));
        when(actionRegistry.routedScope(any())).thenAnswer(call -> call.getArgument(0));
        arnBuilder = mock(ResourceArnBuilder.class);
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withMadeResources(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(6));
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        ResourcePolicyProvider provider = (scope, arn) -> switch (arn) {
            case QUEUE -> List.of(new ResourcePolicyProvider.ResourcePolicy(QUEUE_DENIES_EVERYONE, ACCOUNT, false));
            case BUCKET -> List.of(new ResourcePolicyProvider.ResourcePolicy(BUCKET_DENIES_EVERYONE, ACCOUNT, false));
            case CLUSTER -> List.of(new ResourcePolicyProvider.ResourcePolicy(CLUSTER_DENIES_EVERYONE, ACCOUNT, false));
            case KEY -> List.of(new ResourcePolicyProvider.ResourcePolicy(KEY_POLICY_SILENT_ON_THE_ROOT, ACCOUNT,
                    true));
            default -> List.of();
        };
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.isUnsatisfied()).thenReturn(false);
        when(providers.iterator()).thenAnswer(call -> List.of(provider).iterator());
        filter = new IamEnforcementFilter(config, accountResolver, iamService,
                new IamPolicyEvaluator(new ObjectMapper()), actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext, conditions,
                mock(CloudTrailService.class), mock(CurrentVertxRequest.class), catalog,
                mock(SessionAccountLookup.class), providers, null, Clock.systemUTC(), null, null, requestEndpoints);
    }

    /**
     * What AWS leaves the owner's root to unlock a policy that denies everyone with, a queue's and a bucket's, and two
     * of the calls on a DSQL cluster, which are all left to it.
     */
    static Stream<String> unlockActions() {
        return Stream.of("sqs:GetQueueUrl", "sqs:GetQueueAttributes", "sqs:SetQueueAttributes",
                "s3:GetBucketPolicy", "s3:PutBucketPolicy", "s3:DeleteBucketPolicy",
                "dsql:GetCluster", "dsql:DeleteCluster");
    }

    private static String resourceOf(String action) {
        return switch (action.split(":", 2)[0]) {
            case "sqs" -> QUEUE;
            case "kms" -> KEY;
            case "dsql" -> CLUSTER;
            default -> BUCKET;
        };
    }

    private static String scpDenying(String action) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"%s","Resource":"*"}]}""".formatted(action);
    }

    private static RequestConnection through(String policy) {
        return new RequestConnection("10.0.1.25", false, Map.of()).through(new RequestEndpoint(
                "vpce-0123456789abcdef0", "vpc-0a1b2c3d", "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d",
                "10.0.1.25", ACCOUNT, null, null, policy));
    }

    private static String signedBy(String accessKey, String action) {
        return "AWS4-HMAC-SHA256 Credential=" + accessKey + "/20261220/us-east-1/" + action.split(":", 2)[0]
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }

    /** The access key a signature, or the credential of one, names. */
    private static String keyOf(String signature) {
        String credential = signature.contains("Credential=")
                ? signature.substring(signature.indexOf("Credential=") + "Credential=".length()) : signature;
        return credential.substring(0, credential.indexOf('/'));
    }

    /**
     * What refuses {@code accessKey}'s {@code action} on {@code resource} asked as {@code entry} asks it: the
     * refusal's message, empty when it is allowed.
     */
    private Optional<String> refusal(Entry entry, String accessKey, String action, String resource) {
        String authorization = signedBy(accessKey, action);
        switch (entry) {
            case REQUEST -> {
                ContainerRequestContext request = mock(ContainerRequestContext.class);
                when(request.getHeaderString("Authorization")).thenReturn(authorization);
                when(actionRegistry.resolve(action.split(":", 2)[0], request)).thenReturn(action);
                when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any()))
                        .thenReturn(List.of(resource));
                when(arnBuilder.build(any(), any(), any(), any())).thenReturn(resource);
                filter.filter(request);
                ArgumentCaptor<Response> aborted = ArgumentCaptor.forClass(Response.class);
                verify(request, atLeast(0)).abortWith(aborted.capture());
                return aborted.getAllValues().stream().map(response -> String.valueOf(response.getEntity()))
                        .findFirst();
            }
            case SIGNED_CALLER -> {
                return filter.signedCallerRefusal(authorization, action, resource, Map.of())
                        .map(IamEnforcementFilter.CallerRefusal::message);
            }
            default -> {
                try {
                    filter.authorizeAdditionalResource(authorization, action, resource);
                    return Optional.empty();
                } catch (AwsException refused) {
                    return Optional.of(refused.getMessage());
                }
            }
        }
    }

    private void assertAllowed(String accessKey, String action, String why) {
        for (Entry entry : Entry.values()) {
            Optional<String> refused = refusal(entry, accessKey, action, resourceOf(action));
            assertFalse(refused.isPresent(), why + " (" + entry + " " + action + "): " + refused.orElse(""));
        }
    }

    private void assertRefused(String accessKey, String action, String why) {
        for (Entry entry : Entry.values()) {
            assertTrue(refusal(entry, accessKey, action, resourceOf(action)).isPresent(),
                    why + " (" + entry + " " + action + ")");
        }
    }

    /** With nothing above it, the owner's root calls the actions that unlock a policy denying everyone. */
    @ParameterizedTest
    @MethodSource("unlockActions")
    void theRootCallsTheUnlockActionsPastAPolicyThatDeniesEveryone(String action) {
        assertAllowed(ACCOUNT, action, "the root is past the policy");

        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(ALLOWS_EVERYTHING)));
        assertAllowed(ACCOUNT, action, "the root is past the policy under a ceiling that allows the action");
    }

    /** A service control policy that denies the action refuses the root, as it does without a policy denying all. */
    @ParameterizedTest
    @MethodSource("unlockActions")
    void aServiceControlPolicyStillRefusesTheRootTheUnlockActions(String action) {
        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(scpDenying(action))));

        assertRefused(ACCOUNT, action, "the service control policy denies the action");
    }

    /** A service control policy that allows only other actions refuses the root the ones it leaves out. */
    @ParameterizedTest
    @MethodSource("unlockActions")
    void aServiceControlPolicyThatDoesNotAllowTheActionRefusesTheRoot(String action) {
        String allowsOnlyDeletingTheQueue = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sqs:DeleteQueue","Resource":"*"}]}""";
        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(allowsOnlyDeletingTheQueue)));

        assertRefused(ACCOUNT, action, "the service control policy allows nothing of the action");
    }

    /** The policy of the VPC endpoint the request was made through refuses what it does not allow, the root too. */
    @ParameterizedTest
    @MethodSource("unlockActions")
    void anEndpointPolicyStillHoldsTheRootToTheUnlockActions(String action) {
        routedOn = through(ENDPOINT_ALLOWS_ONLY_SENDING_AND_READING_OBJECTS);
        for (Entry entry : Entry.values()) {
            Optional<String> refused = refusal(entry, ACCOUNT, action, resourceOf(action));
            assertTrue(refused.isPresent(), "the endpoint's policy allows nothing of the action (" + entry + ")");
            if (entry != Entry.REQUEST) {
                assertTrue(refused.get().contains("VPC endpoint policy"), refused.get());
            }
        }

        routedOn = through(ENDPOINT_ALLOWS_EVERYTHING);
        assertAllowed(ACCOUNT, action, "the endpoint's policy allows the action, and the policy denying all is past");

        routedOn = through(null);
        assertAllowed(ACCOUNT, action, "an endpoint with the default policy allows the action");
    }

    /** What the policy denies the root besides the unlock actions it still denies: nothing else is let past it. */
    @ParameterizedTest
    @ValueSource(strings = {"sqs:SendMessage", "sqs:ReceiveMessage", "sqs:DeleteQueue", "sqs:PurgeQueue",
            "s3:GetObject", "s3:PutBucketTagging", "s3:DeleteBucket"})
    void everyOtherActionIsStillRefusedTheRootByThePolicy(String action) {
        assertRefused(ACCOUNT, action, "the policy denies everyone this action");

        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(ALLOWS_EVERYTHING)));
        assertRefused(ACCOUNT, action, "the policy denies the root under a ceiling that allows the action");
    }

    /** Only the root is past the policy: an IAM user the policy denies is refused the unlock actions too. */
    @ParameterizedTest
    @MethodSource("unlockActions")
    void anIamUserIsStillRefusedByThePolicyThatDeniesEveryone(String action) {
        assertRefused(USER_KEY, action, "the user's own policies allow it, the resource's deny it");
    }

    /** The root of another account is not the owner's root: the owner's policy refuses it the unlock actions. */
    @ParameterizedTest
    @MethodSource("unlockActions")
    void theRootOfAnotherAccountIsStillRefusedByThePolicyThatDeniesEveryone(String action) {
        when(iamService.effectiveScpLevels(OTHER_ACCOUNT)).thenReturn(List.of(List.of(ALLOWS_EVERYTHING)));

        for (Entry entry : List.of(Entry.SIGNED_CALLER, Entry.ADDITIONAL_RESOURCE)) {
            assertTrue(refusal(entry, OTHER_ACCOUNT, action, resourceOf(action)).isPresent(),
                    "the owner's policy denies the root of another account (" + entry + " " + action + ")");
        }
    }

    /**
     * A key whose policy has to allow the root and doesn't refuses it, as a policy denying everyone refuses what it
     * names, with a ceiling over the root and without one.
     */
    @Test
    void aKeyPolicySilentOnTheRootStillRefusesIt() {
        for (Entry entry : List.of(Entry.SIGNED_CALLER, Entry.ADDITIONAL_RESOURCE)) {
            assertTrue(refusal(entry, ACCOUNT, "kms:Decrypt", KEY).isPresent(),
                    "the key's policy gives the root nothing (" + entry + ")");
        }

        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(ALLOWS_EVERYTHING)));
        for (Entry entry : List.of(Entry.SIGNED_CALLER, Entry.ADDITIONAL_RESOURCE)) {
            assertTrue(refusal(entry, ACCOUNT, "kms:Decrypt", KEY).isPresent(),
                    "the key's policy gives the root under a ceiling nothing (" + entry + ")");
        }
    }
}
