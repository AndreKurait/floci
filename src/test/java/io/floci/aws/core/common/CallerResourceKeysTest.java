package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A call a signed caller's credentials make through a service on a stored resource (an integration that passes the
 * caller through to a Lambda function) is checked with the keys the resource gives the same call made directly, its
 * tags as {@code aws:ResourceTag}, so a Deny on them holds.
 */
class CallerResourceKeysTest {

    private static final String ACCOUNT = "111122223333";
    private static final String USER = "arn:aws:iam::" + ACCOUNT + ":user/team/caller";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:orders";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT
            + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String ACTION = "lambda:InvokeFunction";
    private static final String ALLOW_BUT_NOT_TEAM_X = "{\"Statement\":["
            + "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"},"
            + "{\"Effect\":\"Deny\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"*\","
            + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"x\"}}}]}";

    private static final String OBJECT = "arn:aws:s3:::orders/2026/12.json";

    private EmulatorConfig config;
    private IamService iam;
    private IamConditionContextResolver conditions;
    private ResourcePolicyProvider provider;
    private CallerCallAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        iam = mock(IamService.class);
        when(iam.resolveAccountId("key")).thenReturn(Optional.of(ACCOUNT));
        when(iam.resolveCallerArns("key")).thenReturn(Optional.of(new IamService.CallerArns(USER, USER)));
        when(iam.resolveCallerContext(eq("key"), any()))
                .thenReturn(CallerContext.of(List.of(ALLOW_BUT_NOT_TEAM_X)));
        provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(ignored -> List.of(provider).iterator());
        Instance<ScpProvider> scps = mock(Instance.class);
        when(scps.isResolvable()).thenReturn(false);
        conditions = mock(IamConditionContextResolver.class);
        authorizer = new CallerCallAuthorizer(config, iam, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, scps, Clock.fixed(Instant.parse("2026-12-22T12:00:00Z"), ZoneOffset.UTC),
                conditions);
    }

    @Test
    void aDenyOnTheResourcesTagsRefusesTheCall() {
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/team", List.of("x")));

        assertEquals(Decision.DENY,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    @Test
    void aResourceWithoutTheDeniedTagIsAllowed() {
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/team", List.of("y")));

        assertEquals(Decision.ALLOW,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    @Test
    void theCheckWithoutTheResourcesKeysDoesNotSeeTheTagAndAllows() {
        assertEquals(Decision.ALLOW, authorizer.authorize("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    @Test
    void aResourceWhoseKeysCannotBeReadIsRefused() {
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenThrow(new IllegalStateException("tags unreadable"));

        assertEquals(Decision.DENY,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    /**
     * "Unless the key policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key": the
     * caller's own Allow opens no key whose policy allows neither the caller nor its account.
     */
    @Test
    void aKeyWhosePolicyAllowsNeitherTheCallerNorItsAccountIsRefused() {
        keyPolicyAllowing("arn:aws:iam::" + ACCOUNT + ":user/other");

        assertEquals(Decision.DENY, authorizer.authorize("key", ACCOUNT, USER, "kms:Encrypt", KEY, "aws"));
    }

    @Test
    void aKeyWhosePolicyAllowsTheCallersAccountIsLeftToTheCallersPolicies() {
        keyPolicyAllowing("arn:aws:iam::" + ACCOUNT + ":root");

        assertEquals(Decision.ALLOW, authorizer.authorize("key", ACCOUNT, USER, "kms:Encrypt", KEY, "aws"));
    }

    @Test
    void aKeysGrantToTheCallerAllowsWhatItsPolicyDoesNot() {
        keyPolicyAllowing("arn:aws:iam::" + ACCOUNT + ":user/other");
        when(provider.grantees(eq(KEY), eq("kms:Encrypt"), any(), any())).thenReturn(List.of(USER));

        assertEquals(Decision.ALLOW, authorizer.authorize("key", ACCOUNT, USER, "kms:Encrypt", KEY, "aws"));
    }

    @Test
    void aResourceWhoseSettingsRefuseTheCallersAccountIsRefused() {
        when(provider.refuses(FUNCTION, ACTION, ACCOUNT)).thenReturn(true);

        assertEquals(Decision.DENY, authorizer.authorize("key", ACCOUNT, USER, ACTION, FUNCTION, "aws"));
    }

    /**
     * A bucket's ARN names no Region: a statement on {@code aws:RequestedRegion} is decided by the one the call is
     * made in, which its keys name.
     */
    @ParameterizedTest
    @CsvSource({"Deny, us-east-1, DENY", "Deny, eu-west-1, ALLOW", "Allow, us-east-1, ALLOW", "Allow, eu-west-1, DENY"})
    void aStatementOnTheRegionHoldsForAnObjectWhoseArnNamesNone(String effect, String region, Decision decision) {
        callerMayPutOnlyWhere(effect, region);

        assertEquals(decision, putObject(IamConditionContextResolver.regionCalledContext("us-east-1")));
    }

    /** S3 serves a bucket at its own Region's endpoint, which is the Region a direct request on it is called in. */
    @ParameterizedTest
    @CsvSource({"Deny, eu-west-1, DENY", "Deny, us-east-1, ALLOW"})
    void aBucketsOwnRegionIsTheOneCalled(String effect, String region, Decision decision) {
        callerMayPutOnlyWhere(effect, region);
        when(provider.resourceRegion("s3", OBJECT)).thenReturn("eu-west-1");

        assertEquals(decision, putObject(IamConditionContextResolver.regionCalledContext("us-east-1")));
    }

    @Test
    void aCallInARegionNobodyNamesIsRefused() {
        callerMayPutOnlyWhere("Deny", "us-east-1");

        assertEquals(Decision.DENY, putObject(Map.of()));
    }

    /** The ARN of a document of AWS's own names no account, and a bucket's names none for any bucket. */
    @Test
    void aResourceOfNoNamedAccountIsDecidedByTheCallersPoliciesAndAnotherAccountsBucketIsNot() {
        String document = "arn:aws:ssm:us-east-1::document/AWS-RunShellScript";
        when(iam.resolveCallerContext(eq("key"), any())).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":["ssm:SendCommand","s3:PutObject"],
                "Resource":["%s","%s"]}}""".formatted(document, OBJECT))));

        assertEquals(Decision.ALLOW, authorizer.authorize("key", ACCOUNT, USER, "ssm:SendCommand", document, "aws"));
        assertEquals(Decision.DENY, authorizer.authorize("key", ACCOUNT, USER, "ssm:SendCommand",
                document.replace("Shell", "PowerShell"), "aws"));

        when(provider.getResourcePolicies("s3", "s3:PutObject", OBJECT))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(null, "444455556666")));
        assertEquals(Decision.DENY, putObject(IamConditionContextResolver.regionCalledContext("us-east-1")));
    }

    private Decision putObject(Map<String, List<String>> keys) {
        return authorizer.authorize("key", ACCOUNT, USER, "s3:PutObject", OBJECT, "aws", keys);
    }

    /**
     * The caller's policy allows everything, only in {@code region} for an Allow and everywhere else for a Deny; the
     * bucket is its account's and has no policy.
     */
    private void callerMayPutOnlyWhere(String effect, String region) {
        when(provider.getResourcePolicies("s3", "s3:PutObject", OBJECT))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(null, ACCOUNT)));
        String statement = "{\"Effect\":\"" + effect + "\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"" + region + "\"}}}";
        when(iam.resolveCallerContext(eq("key"), any())).thenReturn(CallerContext.of(List.of("{\"Statement\":["
                + ("Deny".equals(effect) ? "{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}," : "")
                + statement + "]}")));
    }

    private void keyPolicyAllowing(String principal) {
        when(provider.getResourcePolicies("kms", "kms:Encrypt", KEY)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy("{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{"
                        + "\"AWS\":\"" + principal + "\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}}", ACCOUNT)));
    }

    @Test
    void theRequestsOwnKeysAreGivenToTheResourcesSoADenyOnTheTagHolds() {
        Map<String, List<String>> request = Map.of("lambda:SourceFunctionArn", List.of(FUNCTION));
        when(conditions.withResourceContext(eq(request), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("lambda:SourceFunctionArn", List.of(FUNCTION),
                        "aws:ResourceTag/team", List.of("x")));

        assertEquals(Decision.DENY,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws", request));
    }

    @Test
    void theRequestsOwnKeysDoNotHideAResourceWithoutTheDeniedTag() {
        Map<String, List<String>> request = Map.of("lambda:SourceFunctionArn", List.of(FUNCTION));
        when(conditions.withResourceContext(eq(request), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("lambda:SourceFunctionArn", List.of(FUNCTION),
                        "aws:ResourceTag/team", List.of("y")));

        assertEquals(Decision.ALLOW,
                authorizer.authorizeWithResourceKeys("key", ACCOUNT, USER, ACTION, FUNCTION, "aws", request));
    }

    @Test
    void aRequestsTransportFactsAndTheResourcesTagsAreBothSeen() {
        when(conditions.withResourceContext(
                eq(Map.of("aws:SourceIp", List.of("192.0.2.1"), "aws:SecureTransport", List.of("true"))),
                eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("aws:SourceIp", List.of("192.0.2.1"), "aws:SecureTransport", List.of("true"),
                        "aws:ResourceTag/team", List.of("x")));

        assertEquals(Decision.DENY, authorizer.authorizeRequestWithResourceKeys(
                "key", ACCOUNT, USER, ACTION, FUNCTION, "aws", "192.0.2.1", true));
    }

    @Test
    void aRequestOnAResourceWhoseKeysCannotBeReadIsRefused() {
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenThrow(new IllegalStateException("tags unreadable"));

        assertEquals(Decision.DENY, authorizer.authorizeRequestWithResourceKeys(
                "key", ACCOUNT, USER, ACTION, FUNCTION, "aws", "192.0.2.1", true));
    }

    @Test
    void anAnonymousRequestOnAResourceWithTheDeniedTagIsRefused() {
        publicPolicyDenyingTeamX();
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/team", List.of("x")));

        assertEquals(Decision.DENY, authorizer.authorizeAnonymousResource(ACTION, FUNCTION, "192.0.2.1", true));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                authorizer.evaluateAnonymousResourcePolicy(ACTION, FUNCTION, "192.0.2.1", true));
    }

    @Test
    void anAnonymousRequestOnAResourceWithoutTheDeniedTagIsAllowed() {
        publicPolicyDenyingTeamX();
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/team", List.of("y")));

        assertEquals(Decision.ALLOW, authorizer.authorizeAnonymousResource(ACTION, FUNCTION, "192.0.2.1", true));
        assertEquals(ResourcePolicyDecision.ALLOW,
                authorizer.evaluateAnonymousResourcePolicy(ACTION, FUNCTION, "192.0.2.1", true));
    }

    @Test
    void anAnonymousRequestOnAResourceWhoseKeysCannotBeReadIsRefused() {
        publicPolicyDenyingTeamX();
        when(conditions.withResourceContext(any(), eq(ACTION), eq(FUNCTION)))
                .thenThrow(new IllegalStateException("tags unreadable"));

        assertEquals(Decision.DENY, authorizer.authorizeAnonymousResource(ACTION, FUNCTION, "192.0.2.1", true));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                authorizer.evaluateAnonymousResourcePolicy(ACTION, FUNCTION, "192.0.2.1", true));
    }

    @Test
    void anAnonymousRequestOnAResourceWithNoPolicyReadsNoKeys() {
        assertEquals(Decision.ALLOW, authorizer.authorizeAnonymousResource(ACTION, FUNCTION, "192.0.2.1", true));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                authorizer.evaluateAnonymousResourcePolicy(ACTION, FUNCTION, "192.0.2.1", true));
        verifyNoInteractions(conditions);
    }

    @Test
    void withEnforcementOffNothingIsRead() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertEquals(Decision.ALLOW,
                authorizer.authorizeWithResourceKeys(null, null, null, ACTION, FUNCTION, "aws"));
        verifyNoInteractions(conditions);
    }

    private void publicPolicyDenyingTeamX() {
        String policy = "{\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"lambda:InvokeFunction\","
                + "\"Resource\":\"" + FUNCTION + "\"},"
                + "{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"lambda:InvokeFunction\","
                + "\"Resource\":\"" + FUNCTION + "\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"x\"}}}]}";
        when(provider.getResourcePolicies("lambda", FUNCTION))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(policy, ACCOUNT)));
    }
}
