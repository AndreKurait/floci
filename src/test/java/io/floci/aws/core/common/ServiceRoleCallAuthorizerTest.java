package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ServiceRoleCallAuthorizerTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER = "444455556666";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/service-role/events";
    private static final String RULE = "arn:aws:events:us-east-1:" + ACCOUNT + ":rule/bus/orders";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:receiver:live";
    private static final String INVOKE = "lambda:InvokeFunction";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT
            + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String OBJECT = "arn:aws:s3:::orders/2026/12.json";
    private static final String GROUP = "arn:aws:codedeploy:us-east-1:" + ACCOUNT + ":deploymentgroup:orders/blue";
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";
    private static final String DENY = ALLOW.replace("Allow", "Deny");
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":{"Effect":"Allow",
            "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole",
            "Condition":{"ArnEquals":{"aws:SourceArn":"%s"},
            "StringEquals":{"aws:SourceAccount":"%s"}}}}""".formatted(RULE, ACCOUNT);

    private static final String ALARM = "arn:aws:cloudwatch:us-east-1:" + ACCOUNT + ":alarm:health";
    private static final String DESCRIBE_ALARMS = "cloudwatch:DescribeAlarms";
    private static final String APPCONFIG_TRUST = """
            {"Statement":{"Effect":"Allow","Principal":{"Service":"appconfig.amazonaws.com"},
            "Action":"sts:AssumeRole"}}""";

    private static final Instant NOW = Instant.parse("2026-10-26T16:00:00Z");

    private final Map<String, IamService.CallerArns> sessions = new HashMap<>();
    private Clock clock;
    private IamService iam;
    private IamRole role;
    private EmulatorConfig.IamServiceConfig config;
    private ResourcePolicyProvider provider;
    private ScpProvider scps;
    private IamConditionContextResolver conditions;
    private ServiceRoleCallAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig emulator = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        config = emulator.services().iam();
        when(config.enforcementEnabled()).thenReturn(true);
        iam = mock(IamService.class);
        role = new IamRole();
        role.setArn(ROLE);
        role.setRoleName("events");
        role.setRoleId("AROAEXAMPLE");
        doAnswer(invocation -> {
            String key = invocation.getArgument(1);
            String arn = invocation.getArgument(4);
            String sessionName = invocation.getArgument(7);
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            sessions.put(key, new IamService.CallerArns(
                    AwsArnUtils.Arn.global(parsed.partition(), "sts", parsed.accountId(),
                            "assumed-role/events/" + sessionName).toString(), arn,
                    IamService.CallerArns.TYPE_ASSUMED_ROLE, invocation.getArgument(8), null,
                    role.getPermissionsBoundaryArn() != null).withTokenIssueTime(NOW).withPrincipalTags(role.getTags()));
            return null;
        }).when(iam).registerSessionForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), any(Instant.class), isNull(), anyString(), nullable(String.class));
        when(iam.resolveCallerArns(anyString())).thenAnswer(invocation -> Optional.ofNullable(sessions.get(invocation.getArgument(0))));
        when(iam.resolveCallerContext(anyString(), any(Instant.class)))
                .thenAnswer(invocation -> iam.resolvePrincipalContext(role.getArn()));
        doAnswer(invocation -> {
            sessions.remove(invocation.getArgument(1));
            return null;
        }).when(iam).unregisterSession(anyString(), anyString());
        role.setAssumeRolePolicyDocument(TRUST);
        when(iam.findRole(ACCOUNT, "events")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW)));
        provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        scps = mock(ScpProvider.class);
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(true);
        when(scpInstance.get()).thenReturn(scps);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        clock = mock(Clock.class);
        when(clock.instant()).thenReturn(NOW);
        conditions = mock(IamConditionContextResolver.class);
        when(conditions.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        authorizer = new ServiceRoleCallAuthorizer(emulator, iam,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator), evaluator, providers, scpInstance,
                conditions, clock);
    }

    @Test
    void aRoleNamedWithoutItsPathIsTheArnIamHoldsItUnder() {
        role.setPath("/service-role/");

        assertEquals(Optional.of(ROLE), authorizer.heldRoleArn(ACCOUNT, "events"));
        assertEquals(Optional.of(ROLE), authorizer.heldRoleArn(ACCOUNT, "/service-role/events"));
        assertEquals(Optional.empty(), authorizer.heldRoleArn(ACCOUNT, "/other/events"));
        assertEquals(Optional.empty(), authorizer.heldRoleArn(ACCOUNT, "missing"));
        assertEquals(Optional.empty(), authorizer.heldRoleArn(OTHER, "events"));
    }

    /**
     * A trust policy conditioned on {@code sts:ExternalId}, as the Firehose developer guide's is, trusts the service
     * only when its assume request carries that id.
     */
    @Test
    void aTrustConditionOnTheExternalIdHoldsOnlyWhenTheServiceSendsIt() {
        String stream = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/orders";
        role.setAssumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}}""".formatted(ACCOUNT));
        String object = "arn:aws:s3:::orders/2026/12/20/part";
        // The bucket exists, in the role's account, with no policy of its own: S3 names its owner all the same.
        when(provider.getResourcePolicies("s3", object))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(null, ACCOUNT)));

        assertEquals(Decision.ALLOW, authorizer.authorize("firehose", ROLE, "s3:PutObject", object, stream, ACCOUNT,
                Map.of("sts:ExternalId", List.of(ACCOUNT))));
        assertEquals(Decision.DENY, authorizer.authorize("firehose", ROLE, "s3:PutObject", object, stream, ACCOUNT,
                Map.of("sts:ExternalId", List.of(OTHER))));
        assertEquals(Decision.DENY, authorizer.authorize("firehose", ROLE, "s3:PutObject", object, stream, ACCOUNT));
        assertTrue(sessions.isEmpty());
    }

    /**
     * "Unless the key policy explicitly allows it, you cannot use IAM policies to allow access to a KMS key": the
     * role's own Allow opens no key whose policy allows neither the role nor its account.
     */
    @ParameterizedTest
    @CsvSource({"user/other, DENY", "root, ALLOW", "role/service-role/events, ALLOW"})
    void aKeyIsOpenOnlyToARoleItsPolicyAllowsItselfOrThroughItsAccount(String principal, Decision decision) {
        when(provider.getResourcePolicies("kms", "kms:Decrypt", KEY)).thenReturn(List.of(keyPolicy(principal)));

        assertEquals(decision, authorizer.authorize("events", ROLE, "kms:Decrypt", KEY, RULE, ACCOUNT));
    }

    @Test
    void aKeysGrantToTheRoleAllowsWhatItsPolicyDoesNot() {
        when(provider.getResourcePolicies("kms", "kms:Decrypt", KEY)).thenReturn(List.of(keyPolicy("user/other")));
        when(provider.grantees(eq(KEY), eq("kms:Decrypt"), any(), any())).thenReturn(List.of(ROLE));

        assertEquals(Decision.ALLOW, authorizer.authorize("events", ROLE, "kms:Decrypt", KEY, RULE, ACCOUNT));
    }

    @Test
    void aResourceWhoseSettingsRefuseTheRolesAccountIsRefused() {
        assertEquals(Decision.ALLOW, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        when(provider.refuses(FUNCTION, INVOKE, ACCOUNT)).thenReturn(true);

        assertEquals(Decision.DENY, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
    }

    /**
     * A bucket's ARN names no Region: a statement on {@code aws:RequestedRegion} is decided by the one the call is
     * made in, that of the resource the service makes it for or, for a call without one, the one its keys name.
     */
    @ParameterizedTest
    @CsvSource({"Deny, us-east-1, DENY", "Deny, eu-west-1, ALLOW", "Allow, us-east-1, ALLOW", "Allow, eu-west-1, DENY"})
    void aStatementOnTheRegionHoldsForAnObjectWhoseArnNamesNone(String effect, String region, Decision decision) {
        roleMayCallOnlyWhere(effect, region);

        assertEquals(decision, authorizer.authorize("events", ROLE, "s3:PutObject", OBJECT, RULE, ACCOUNT));
        assertEquals(decision, putObject(IamConditionContextResolver.regionCalledContext("us-east-1")));
    }

    /** S3 serves a bucket at its own Region's endpoint, which is the Region a direct request on it is called in. */
    @ParameterizedTest
    @CsvSource({"Deny, eu-west-1, DENY", "Deny, us-east-1, ALLOW"})
    void aBucketsOwnRegionIsTheOneCalled(String effect, String region, Decision decision) {
        roleMayCallOnlyWhere(effect, region);
        when(provider.resourceRegion("s3", OBJECT)).thenReturn("eu-west-1");

        assertEquals(decision, authorizer.authorize("events", ROLE, "s3:PutObject", OBJECT, RULE, ACCOUNT));
        assertEquals(decision, putObject(IamConditionContextResolver.regionCalledContext("us-east-1")));
    }

    @Test
    void aCallInARegionNobodyNamesIsRefused() {
        roleMayCallOnlyWhere("Deny", "us-east-1");

        assertEquals(Decision.DENY, putObject(Map.of()));
        assertTrue(sessions.isEmpty());
    }

    /** A write a role that trusts EventBridge for any source may make, with {@code keys} of the call. */
    private Decision putObject(Map<String, List<String>> keys) {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"events.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""");
        return authorizer.authorizeWithoutSourceContext("events", ROLE, "s3:PutObject", OBJECT, ACCOUNT, "aws", keys);
    }

    /**
     * The role's policy allows everything, only in {@code region} for an Allow and everywhere else for a Deny; the
     * bucket is its account's and has no policy.
     */
    private void roleMayCallOnlyWhere(String effect, String region) {
        when(provider.getResourcePolicies("s3", "s3:PutObject", OBJECT))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(null, ACCOUNT)));
        String statement = "{\"Statement\":{\"Effect\":\"" + effect + "\",\"Action\":\"*\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"" + region + "\"}}}}";
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(
                "Deny".equals(effect) ? List.of(ALLOW, statement) : List.of(statement)));
    }

    private static ResourcePolicyProvider.ResourcePolicy keyPolicy(String principal) {
        return new ResourcePolicyProvider.ResourcePolicy("""
                {"Statement":{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:%s"},"Action":"kms:*",
                "Resource":"*"}}""".formatted(ACCOUNT, principal), ACCOUNT);
    }

    // Catches: a service's own call, which AWS makes over TLS, refused by a role or resource policy that requires TLS.
    @Test
    void theServicesOwnCallMeetsAPolicyThatRequiresTls() {
        String allowTls = """
                {"Statement":{"Effect":"Allow","Action":"*","Resource":"*",
                "Condition":{"Bool":{"aws:SecureTransport":"true"}}}}""";
        String denyPlain = """
                {"Statement":{"Effect":"Deny","Principal":"*","Action":"*","Resource":"*",
                "Condition":{"BoolIfExists":{"aws:SecureTransport":"false"}}}}""";
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(allowTls)));
        assertEquals(Decision.ALLOW, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        assertEquals(Decision.ALLOW, authorizer.authorizeUnscoped("events", ROLE, "logs:DescribeLogGroups", RULE,
                ACCOUNT, "us-east-1"));

        when(provider.getResourcePolicies("lambda", FUNCTION))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(denyPlain, ACCOUNT)));
        assertEquals(Decision.ALLOW, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));

        when(provider.getResourcePolicies("lambda", FUNCTION)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy(denyPlain.replace("false", "true"), ACCOUNT)));
        assertEquals(Decision.DENY, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT),
                "the resource's policy sees the key too");
    }

    // Catches: a role whose trust policy requires TLS not assumed by the service it trusts.
    @Test
    void theServicesRequestForTheRoleMeetsATrustPolicyThatRequiresTls() {
        String condition = "\"Condition\":{\"Bool\":{\"aws:SecureTransport\":\"true\"},";
        role.setAssumeRolePolicyDocument(TRUST.replace("\"Condition\":{", condition));

        assertEquals(Decision.ALLOW, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        assertTrue(authorizer.mayAssume("events", ROLE, RULE, ACCOUNT, Map.of()));

        role.setAssumeRolePolicyDocument(TRUST.replace("\"Condition\":{", condition.replace("true", "false")));
        assertEquals(Decision.DENY, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        assertFalse(authorizer.mayAssume("events", ROLE, RULE, ACCOUNT, Map.of()));
        assertTrue(sessions.isEmpty());
    }

    // Catches: a request known to be sent in plain text let past a Deny on aws:SecureTransport false.
    @Test
    void aRequestKnownToBePlainIsStillDeniedByAPolicyThatRequiresTls() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW, """
                {"Statement":{"Effect":"Deny","Action":"*","Resource":"*",
                "Condition":{"Bool":{"aws:SecureTransport":"false"}}}}""")));
        role.setAssumeRolePolicyDocument(APPCONFIG_TRUST);

        assertEquals(Decision.DENY, authorizer.authorizeWithoutSourceContext("appconfig", ROLE, DESCRIBE_ALARMS,
                ALARM, ACCOUNT, "aws", Map.of("aws:SecureTransport", List.of("false"))));
        assertEquals(Decision.ALLOW, authorizer.authorizeWithoutSourceContext("appconfig", ROLE, DESCRIBE_ALARMS,
                ALARM, ACCOUNT, "aws", Map.of()));
    }

    @Test
    void whetherAServiceMayAssumeARoleIsAnsweredFromItsTrustAlone() {
        String stream = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/orders";
        Map<String, List<String>> externalId = Map.of("sts:ExternalId", List.of(ACCOUNT));
        role.setAssumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}}""".formatted(ACCOUNT));

        assertTrue(authorizer.mayAssume("firehose", ROLE, stream, ACCOUNT, externalId));
        assertFalse(authorizer.mayAssume("firehose", ROLE, stream, ACCOUNT, Map.of()));
        assertFalse(authorizer.mayAssume("lambda", ROLE, stream, ACCOUNT, externalId));
        assertFalse(authorizer.mayAssume("firehose", ROLE + "-gone", stream, ACCOUNT, externalId));
        assertFalse(authorizer.mayAssume("firehose", ROLE, stream.replace(ACCOUNT, OTHER), ACCOUNT, externalId));
        assertFalse(authorizer.mayAssume("firehose", ROLE, "orders", ACCOUNT, externalId));
        assertTrue(sessions.isEmpty());
    }

    /**
     * The role is assumed for the service and the resource the call is for: a trust policy that names another service
     * principal, or conditions aws:SourceArn on another stream, refuses the write whatever the role's policies allow.
     */
    @Test
    void aTrustPolicyWithoutTheServiceOrForAnotherSourceRefusesTheWrite() {
        String stream = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/orders";
        String object = "arn:aws:s3:::orders/2026/12/20/part";
        when(provider.getResourcePolicies("s3", object))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(null, ACCOUNT)));
        Map<String, List<String>> externalId = Map.of("sts:ExternalId", List.of(ACCOUNT));

        role.setAssumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}}""");
        assertEquals(Decision.DENY, authorizer.authorize("firehose", ROLE, "s3:PutObject", object, stream, ACCOUNT,
                externalId));

        role.setAssumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}}""".formatted(stream.replace("orders", "other")));
        assertEquals(Decision.DENY, authorizer.authorize("firehose", ROLE, "s3:PutObject", object, stream, ACCOUNT,
                externalId));

        role.setAssumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"ArnEquals":{"aws:SourceArn":"%s"},"StringEquals":{"aws:SourceAccount":"%s"}}}}"""
                .formatted(stream, ACCOUNT));
        assertEquals(Decision.ALLOW, authorizer.authorize("firehose", ROLE, "s3:PutObject", object, stream, ACCOUNT,
                externalId));
        assertTrue(sessions.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "eu-west-1"})
    void unscopedServiceCallsUseWildcardResourceAndTheRequestedRegion(String region) {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""");
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":"elasticloadbalancing:DescribeInstanceHealth",
                "Resource":"*","Condition":{"StringEquals":{"aws:RequestedRegion":"us-east-1"}}}}""")));
        assertEquals("us-east-1".equals(region) ? Decision.ALLOW : Decision.DENY,
                authorizer.authorizeUnscopedWithoutSourceContext("codedeploy", ROLE,
                        "elasticloadbalancing:DescribeInstanceHealth", ACCOUNT, region));
        assertTrue(sessions.isEmpty());
        verify(provider, never()).getResourcePolicies(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"scoped-grant", "explicit-deny", "boundary", "scp", "wrong-account", "wrong-partition",
            "trust-source"})
    void unscopedServiceCallsRetainRoleAndPolicyBoundaries(String refusal) {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""");
        switch (refusal) {
            case "scoped-grant" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(CallerContext.of(List.of(ALLOW.replace("\"Resource\":\"*\"",
                            "\"Resource\":\"arn:aws:elasticloadbalancing:us-east-1:111122223333:loadbalancer/app\""))));
            case "explicit-deny" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(CallerContext.of(List.of(ALLOW, DENY)));
            case "boundary" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(new CallerContext(List.of(ALLOW), null, DENY));
            case "scp" -> when(scps.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(DENY)));
            case "trust-source" -> role.setAssumeRolePolicyDocument(TRUST.replace("events.amazonaws.com",
                    "codedeploy.amazonaws.com"));
            default -> { }
        }
        assertEquals(Decision.DENY, authorizer.authorizeUnscopedWithoutSourceContext("codedeploy", ROLE,
                "elasticloadbalancing:DescribeInstanceHealth", "wrong-account".equals(refusal) ? OTHER : ACCOUNT,
                "wrong-partition".equals(refusal) ? "cn-north-1" : "us-east-1"));
        assertTrue(sessions.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "staging"})
    void serviceRoleResourceTagConditionsUseTheActualResource(String stage) {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""");
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":"elasticloadbalancing:RegisterInstancesWithLoadBalancer",
                "Resource":"*","Condition":{"StringEquals":{"elasticloadbalancing:ResourceTag/Stage":"prod"}}}}""")));
        assertEquals("prod".equals(stage) ? Decision.ALLOW : Decision.DENY,
                authorizer.authorizeWithoutSourceContext("codedeploy", ROLE,
                        "elasticloadbalancing:RegisterInstancesWithLoadBalancer",
                        "arn:aws:elasticloadbalancing:us-east-1:111122223333:loadbalancer/app",
                        ACCOUNT, "aws", Map.of("elasticloadbalancing:ResourceTag/Stage", List.of(stage))));
        assertTrue(sessions.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"allow", "deny", "principal-missing", "context-missing",
            "provider-failure", "resolution-failure", "registration-failure"})
    void issuedCredentialIsRevokedAfterEveryEvaluationOutcome(String outcome) {
        switch (outcome) {
            case "deny" -> when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(DENY)));
            case "principal-missing" -> when(iam.resolveCallerArns(anyString())).thenReturn(Optional.empty());
            case "context-missing" -> when(iam.resolveCallerContext(anyString(), any(Instant.class))).thenReturn(null);
            case "provider-failure" -> when(scps.effectiveScpLevels(ACCOUNT)).thenThrow(new IllegalStateException("provider"));
            case "resolution-failure" -> when(iam.resolveCallerContext(anyString(), any(Instant.class)))
                    .thenThrow(new IllegalStateException("resolution"));
            case "registration-failure" -> doThrow(new IllegalStateException("registration"))
                    .when(iam).registerSessionForAccount(anyString(), anyString(), anyString(), anyString(),
                            anyString(), any(Instant.class), isNull(), anyString(), nullable(String.class));
            default -> { }
        }
        if (outcome.endsWith("failure")) {
            assertThrows(IllegalStateException.class, () -> authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        } else {
            assertEquals(outcome.equals("allow") ? Decision.ALLOW : Decision.DENY,
                    authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        }
        assertTrue(sessions.isEmpty());
        verify(iam).registerSessionForAccount(eq(ACCOUNT), matches("ASIA[A-F0-9]{16}"), matches("[A-Za-z0-9+/]{40}"),
                matches("[A-Za-z0-9+/]{200}"), eq(ROLE), eq(NOW.plusSeconds(900)), isNull(),
                matches("floci-service-[A-F0-9]{16}"), matches("AROAEXAMPLE:floci-service-[A-F0-9]{16}"));
        verify(iam).unregisterSession(eq(ACCOUNT), matches("ASIA[A-F0-9]{16}"));
    }

    @Test
    void cleanupFailurePreservesTheEvaluationFailure() {
        IllegalStateException providerFailure = new IllegalStateException("provider");
        IllegalStateException cleanupFailure = new IllegalStateException("cleanup");
        when(scps.effectiveScpLevels(ACCOUNT)).thenThrow(providerFailure);
        doThrow(cleanupFailure).when(iam).unregisterSession(anyString(), anyString());
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        assertSame(providerFailure, failure);
        assertArrayEquals(new Throwable[]{cleanupFailure}, failure.getSuppressed());
    }

    @Test
    void deniedTrustDoesNotIssueCredentials() {
        role.setAssumeRolePolicyDocument(TRUST.replace("events.amazonaws.com", "sns.amazonaws.com"));
        assertEquals(Decision.DENY, authorizer.authorize("events", ROLE, INVOKE, FUNCTION, RULE, ACCOUNT));
        verify(iam, never()).registerSessionForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), any(Instant.class), isNull(), anyString(), nullable(String.class));
        assertTrue(sessions.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"allow", "wrong-service", "identity-deny", "boundary-deny", "scp-deny",
            "conditional-source", "missing-role", "wrong-path", "foreign-role", "iam-off"})
    void serviceWithoutSourceContextStillRequiresRolePolicies(String scenario) {
        String apiTrust = """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"sts:AssumeRole"}}""";
        role.setAssumeRolePolicyDocument(apiTrust);
        String requestedRole = ROLE;
        switch (scenario) {
            case "wrong-service" -> role.setAssumeRolePolicyDocument(TRUST);
            case "identity-deny" -> when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(DENY)));
            case "boundary-deny" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(new CallerContext(List.of(ALLOW), null, DENY, null));
            case "scp-deny" -> when(scps.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(DENY)));
            case "conditional-source" -> role.setAssumeRolePolicyDocument(
                    TRUST.replace("events.amazonaws.com", "apigateway.amazonaws.com"));
            case "missing-role" -> when(iam.findRole(ACCOUNT, "events")).thenReturn(Optional.empty());
            case "wrong-path" -> requestedRole = ROLE.replace("service-role/", "other/");
            case "foreign-role" -> requestedRole = ROLE.replace(ACCOUNT, OTHER);
            case "iam-off" -> when(config.enforcementEnabled()).thenReturn(false);
            default -> { }
        }
        assertEquals(scenario.equals("allow") || scenario.equals("iam-off") ? Decision.ALLOW : Decision.DENY,
                authorizer.authorizeWithoutSourceContext("apigateway", requestedRole, INVOKE, FUNCTION, ACCOUNT, "aws"));
    }

    @ParameterizedTest
    @CsvSource({"aws,us-east-1,aws,us-west-2", "aws,us-east-1,aws-cn,cn-north-1",
            "aws,us-east-1,aws-us-gov,us-gov-west-1", "aws-cn,cn-north-1,aws,us-east-1",
            "aws-cn,cn-north-1,aws-cn,cn-northwest-1", "aws-cn,cn-north-1,aws-us-gov,us-gov-west-1",
            "aws-us-gov,us-gov-west-1,aws,us-east-1", "aws-us-gov,us-gov-west-1,aws-cn,cn-north-1",
            "aws-us-gov,us-gov-west-1,aws-us-gov,us-gov-east-1"})
    void sourceContextRequiresTargetInTheSamePartition(String sourcePartition, String sourceRegion,
                                                       String targetPartition, String targetRegion) {
        String executionRole = ROLE.replace("arn:aws:", "arn:" + sourcePartition + ":");
        String source = RULE.replace("arn:aws:", "arn:" + sourcePartition + ":")
                .replace("us-east-1", sourceRegion);
        String target = FUNCTION.replace("arn:aws:", "arn:" + targetPartition + ":")
                .replace("us-east-1", targetRegion);
        role.setArn(executionRole);
        role.setAssumeRolePolicyDocument(TRUST.replace(RULE, source));
        when(iam.resolvePrincipalContext(executionRole)).thenReturn(CallerContext.of(List.of(ALLOW)));
        assertEquals(sourcePartition.equals(targetPartition) ? Decision.ALLOW : Decision.DENY,
                authorizer.authorize("events", executionRole, INVOKE, target, source, ACCOUNT));
    }

    @Test
    void sourceContextPreservesCrossPartitionBypassWhenIamIsDisabled() {
        when(config.enforcementEnabled()).thenReturn(false);
        assertEquals(Decision.ALLOW, authorizer.authorize("events", ROLE, INVOKE,
                FUNCTION.replace("arn:aws:", "arn:aws-cn:"), RULE, ACCOUNT));
        verifyNoInteractions(iam);
    }

    @Test
    void noSourceContextRejectsCrossPartitionTargets() {
        assertEquals(Decision.DENY, authorizer.authorizeWithoutSourceContext("apigateway", ROLE, INVOKE,
                FUNCTION.replace("arn:aws:", "arn:aws-cn:"), ACCOUNT, "aws"));
        verifyNoInteractions(iam);
    }

    @ParameterizedTest
    @CsvSource({"events,trust", "apigateway,trust", "events,identity", "apigateway,identity",
            "events,boundary", "apigateway,boundary", "events,scp", "apigateway,scp",
            "events,resource", "apigateway,resource"})
    void requestTimeConstrainsEveryRolePolicy(String service, String layer) {
        String principal = service + ".amazonaws.com";
        String trustPolicy = """
                {"Statement":{"Effect":"Allow","Principal":{"Service":"%s"},
                "Action":"sts:AssumeRole"}}""".formatted(principal);
        String condition = """
                "Condition":{"DateEquals":{"aws:CurrentTime":"%s"},
                "NumericEquals":{"aws:EpochTime":"%s"}}"""
                .formatted(NOW, NOW.getEpochSecond());
        String policy = """
                {"Statement":{"Effect":"Allow","Action":"*","Resource":"*",%s}}""".formatted(condition);
        role.setAssumeRolePolicyDocument(trustPolicy);
        String target = FUNCTION;
        switch (layer) {
            case "trust" -> role.setAssumeRolePolicyDocument(trustPolicy.replace("}}", "," + condition + "}}"));
            case "identity" -> when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(policy)));
            case "boundary" -> {
                role.setPermissionsBoundaryArn("arn:aws:iam::" + ACCOUNT + ":policy/time-limit");
                when(iam.resolvePrincipalContext(ROLE)).thenReturn(new CallerContext(List.of(ALLOW), null, policy));
            }
            case "scp" -> when(scps.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(policy)));
            case "resource" -> {
                target = FUNCTION.replace(ACCOUNT, OTHER);
                String grant = policy.replace("\"Action\"", "\"Principal\":{\"AWS\":\"" + ROLE + "\"},\"Action\"");
                when(provider.getResourcePolicies("lambda", target))
                        .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(grant, OTHER)));
            }
            default -> fail(layer);
        }
        assertEquals(Decision.ALLOW, timeDecision(service, target));
        verify(clock, times(1)).instant();
        when(clock.instant()).thenReturn(NOW.plusSeconds(1));
        assertEquals(Decision.DENY, timeDecision(service, target));
    }

    @ParameterizedTest
    @ValueSource(strings = {"events", "apigateway"})
    void currentTimeExplicitDenyCannotBeSkipped(String service) {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"%s.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""".formatted(service));
        String deny = """
                {"Statement":{"Effect":"Deny","Action":"*","Resource":"*",
                "Condition":{"DateGreaterThanEquals":{"aws:CurrentTime":"%s"}}}}""".formatted(NOW);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW, deny)));
        assertEquals(Decision.DENY, timeDecision(service, FUNCTION));
    }

    @Test
    void issuedSessionCarriesTokenTimeWithoutServiceSourceContext() {
        String policy = """
                {"Statement":{"Effect":"Allow","Action":"*","Resource":"*","Condition":{
                "DateEquals":{"aws:CurrentTime":"%s","aws:TokenIssueTime":"%s"},
                "Null":{"aws:SourceArn":"true","aws:SourceAccount":"true"}}}}
                """.formatted(NOW, NOW);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(policy)));
        assertEquals(Decision.ALLOW, decide(FUNCTION));
    }

    @ParameterizedTest
    @CsvSource({"events,identity", "apigateway,identity", "events,boundary", "apigateway,boundary",
            "events,scp", "apigateway,scp", "events,resource", "apigateway,resource"})
    void attachedRoleTagsConstrainEveryTargetPolicy(String service, String layer) {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"%s.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""".formatted(service));
        role.setTags(Map.of("team", "orders"));
        String policy = """
                {"Statement":{"Effect":"Allow","Action":"*","Resource":"*",
                "Condition":{"StringEquals":{"aws:PrincipalTag/team":"orders"}}}}""";
        String target = FUNCTION;
        switch (layer) {
            case "identity" -> when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(policy)));
            case "boundary" -> {
                role.setPermissionsBoundaryArn("arn:aws:iam::" + ACCOUNT + ":policy/tag-limit");
                when(iam.resolvePrincipalContext(ROLE)).thenReturn(new CallerContext(List.of(ALLOW), null, policy));
            }
            case "scp" -> when(scps.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(policy)));
            case "resource" -> {
                target = FUNCTION.replace(ACCOUNT, OTHER);
                String grant = policy.replace("\"Action\"", "\"Principal\":{\"AWS\":\"" + ROLE + "\"},\"Action\"");
                when(provider.getResourcePolicies("lambda", target))
                        .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(grant, OTHER)));
            }
            default -> fail(layer);
        }
        assertEquals(Decision.ALLOW, timeDecision(service, target));
        role.setTags(Map.of("team", "payments"));
        assertEquals(Decision.DENY, timeDecision(service, target));
        role.setTags(Map.of());
        assertEquals(Decision.DENY, timeDecision(service, target));
        role.setTags(Map.of("team", "orders"));
        assertEquals(Decision.ALLOW, timeDecision(service, target));
    }

    @ParameterizedTest
    @ValueSource(strings = {"events", "apigateway"})
    void attachedRoleTagsCannotSkipExplicitDeny(String service) {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"%s.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""".formatted(service));
        role.setTags(Map.of("blocked", "yes"));
        String deny = """
                {"Statement":{"Effect":"Deny","Action":"*","Resource":"*",
                "Condition":{"StringEquals":{"aws:PrincipalTag/blocked":"yes"}}}}""";
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW, deny)));
        assertEquals(Decision.DENY, timeDecision(service, FUNCTION));
        role.setTags(Map.of());
        assertEquals(Decision.ALLOW, timeDecision(service, FUNCTION));
    }

    @Test
    void targetRoleTagsAreNotServicePrincipalTrustTags() {
        role.setTags(Map.of("team", "orders"));
        role.setAssumeRolePolicyDocument(TRUST.replace("\"ArnEquals\"",
                "\"StringEqualsIfExists\":{\"aws:PrincipalTag/team\":\"other\"},\"ArnEquals\""));
        assertEquals(Decision.ALLOW, decide(FUNCTION));
    }

    @Test
    void absentAttachedTagsDoNotInventSessionTags() {
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":"*","Resource":"*",
                "Condition":{"Null":{"aws:PrincipalTag/team":"true","aws:TokenIssueTime":"false"}}}}""")));
        assertEquals(Decision.ALLOW, decide(FUNCTION));
    }

    @Test
    void resolvedSessionWithoutTagsCannotBorrowRawRoleTags() {
        role.setTags(Map.of("team", "orders"));
        when(iam.resolveCallerArns(anyString())).thenAnswer(invocation ->
                Optional.ofNullable(sessions.get(invocation.getArgument(0)))
                        .map(principal -> principal.withPrincipalTags(Map.of())));
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":"*","Resource":"*",
                "Condition":{"StringEquals":{"aws:PrincipalTag/team":"orders"}}}}""")));
        assertEquals(Decision.DENY, decide(FUNCTION));
        assertTrue(sessions.isEmpty());
    }

    private Decision timeDecision(String service, String target) {
        return "events".equals(service) ? decide(target)
                : authorizer.authorizeWithoutSourceContext(service, ROLE, INVOKE, target, ACCOUNT, "aws");
    }

    private Decision decide(String target) {
        return authorizer.authorize("events", ROLE, INVOKE, target, RULE, ACCOUNT);
    }

    @Test
    void trustedRoleIdentityAllowsSameAccountWithoutResourceGrant() {
        assertEquals(Decision.ALLOW, decide(FUNCTION));
        verify(scps).effectiveScpLevels(ACCOUNT);
    }

    @Test
    void disabledIamDoesNotResolveRoles() {
        when(config.enforcementEnabled()).thenReturn(false);
        assertEquals(Decision.ALLOW, authorizer.authorize("events", "missing", INVOKE, FUNCTION, RULE, ACCOUNT));
        verifyNoInteractions(iam);
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-service", "wrong-rule", "wrong-account", "explicit-deny", "missing"})
    void trustRefusesWrongPrincipalSourceOrDeny(String change) {
        role.setAssumeRolePolicyDocument(switch (change) {
            case "wrong-service" -> TRUST.replace("events.amazonaws.com", "lambda.amazonaws.com");
            case "wrong-rule" -> TRUST.replace(RULE, RULE + "-other");
            case "wrong-account" -> TRUST.replace(ACCOUNT, OTHER);
            case "explicit-deny" -> TRUST.replace("Allow", "Deny");
            default -> null;
        });
        assertEquals(Decision.DENY, decide(FUNCTION));
        verify(iam, never()).resolvePrincipalContext(ROLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "arn:aws:iam::111122223333:role/other/events",
            "arn:aws:iam::444455556666:role/service-role/events",
            "arn:aws:sts::111122223333:assumed-role/events/session"})
    void invalidForeignOrWrongPathRoleCannotBeAssumed(String requested) {
        assertEquals(Decision.DENY,
                authorizer.authorize("events", requested, INVOKE, FUNCTION, RULE, ACCOUNT));
    }

    @Test
    void removedRoleIsDenied() {
        when(iam.findRole(ACCOUNT, "events")).thenReturn(Optional.empty());
        assertEquals(Decision.DENY, decide(FUNCTION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity-missing", "identity-deny", "boundary-deny", "boundary-missing", "scp-deny", "scp-missing"})
    void identityBoundaryAndEachScpLevelConstrainRole(String kind) {
        switch (kind) {
            case "identity-missing" -> when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
            case "identity-deny" -> when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW, DENY)));
            case "boundary-deny" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(new CallerContext(List.of(ALLOW), null, DENY));
            case "boundary-missing" -> when(iam.resolvePrincipalContext(ROLE))
                    .thenReturn(new CallerContext(List.of(ALLOW), null, ALLOW.replace("\"*\"", "\"s3:GetObject\"")));
            case "scp-deny" -> when(scps.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(ALLOW), List.of(DENY)));
            default -> when(scps.effectiveScpLevels(ACCOUNT))
                    .thenReturn(List.of(List.of(ALLOW), List.of(ALLOW.replace("\"*\"", "\"s3:GetObject\""))));
        }
        assertEquals(Decision.DENY, decide(FUNCTION));
    }

    @Test
    void crossAccountRequiresBothIdentityAndQualifiedResourceGrant() {
        String target = FUNCTION.replace(ACCOUNT, OTHER);
        assertEquals(Decision.DENY, decide(target));
        resourceGrant(target, target, "Allow");
        assertEquals(Decision.ALLOW, decide(target));
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(Decision.DENY, decide(target));
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW)));
        resourceGrant(target, target.replace(":live", ""), "Allow");
        assertEquals(Decision.DENY, decide(target));
        resourceGrant(target, target, "Deny");
        assertEquals(Decision.DENY, decide(target));
    }

    @Test
    void roleCallHasRoleContextAndDoesNotInheritServiceSourceKeys() {
        String conditions = """
                {"Statement":{"Effect":"Allow","Action":"*","Resource":"*","Condition":{
                "StringEquals":{"aws:PrincipalArn":"%s","aws:PrincipalType":"AssumedRole",
                "aws:ResourceAccount":"%s","aws:RequestedRegion":"us-east-1"},
                "Bool":{"aws:PrincipalIsAWSService":"false"},"Null":{"aws:SourceArn":"true"}}}}"""
                .formatted(ROLE, ACCOUNT);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(conditions)));
        assertEquals(Decision.ALLOW, decide(FUNCTION));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void notPrincipalExclusionOnlySparesRolesWithoutBoundary(boolean attached) {
        role.setPermissionsBoundaryArn(attached ? "arn:aws:iam::" + ACCOUNT + ":policy/limit" : null);
        when(iam.resolvePrincipalContext(ROLE))
                .thenReturn(new CallerContext(List.of(ALLOW), null, attached ? ALLOW : null));
        denyExceptEveryone();
        assertEquals(attached ? Decision.DENY : Decision.ALLOW, decide(FUNCTION));
    }

    @Test
    void boundaryAttachmentStillAppliesWhenBoundaryDocumentIsUnavailable() {
        role.setPermissionsBoundaryArn("arn:aws:iam::" + ACCOUNT + ":policy/limit");
        denyExceptEveryone();
        assertEquals(Decision.DENY, decide(FUNCTION));
    }

    @Test
    void actualRoleAndRequestScopeReplaceConflictingResourceContextKeysWithoutMutatingTheInput() {
        role.setAssumeRolePolicyDocument(APPCONFIG_TRUST);
        String policy = """
                {"Statement":{"Effect":"Allow","Action":"cloudwatch:DescribeAlarms","Resource":"%s",
                "Condition":{"StringEquals":{"aws:PrincipalArn":"%s","aws:PrincipalType":"AssumedRole",
                "aws:PrincipalAccount":"%s","aws:ResourceAccount":"%s","aws:RequestedRegion":"us-east-1"},
                "Bool":{"aws:PrincipalIsAWSService":"false"},
                "Null":{"aws:SourceArn":"true","aws:SourceAccount":"true"}}}}"""
                .formatted(ALARM, ROLE, ACCOUNT, ACCOUNT);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(policy)));
        Map<String, List<String>> supplied = Map.of(
                "aws:PrincipalArn", List.of(ROLE + "-other"),
                "aws:PrincipalType", List.of("User"),
                "aws:PrincipalAccount", List.of(OTHER),
                "aws:ResourceAccount", List.of(OTHER),
                "aws:RequestedRegion", List.of("us-west-2"),
                "aws:PrincipalIsAWSService", List.of("true"));
        assertEquals(Decision.ALLOW, authorizer.authorizeWithoutSourceContext(
                "appconfig", ROLE, DESCRIBE_ALARMS, ALARM, ACCOUNT, "aws", supplied));
        assertEquals(List.of(OTHER), supplied.get("aws:PrincipalAccount"));
        assertEquals(List.of("us-west-2"), supplied.get("aws:RequestedRegion"));
        assertTrue(sessions.isEmpty());
    }

    @Test
    void onlyTheExplicitWildcardEntryPointAdmitsACompositeRead() {
        role.setAssumeRolePolicyDocument(APPCONFIG_TRUST);
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":"cloudwatch:DescribeAlarms","Resource":"*"}}""")));
        assertEquals(Decision.DENY, authorizer.authorizeWithoutSourceContext(
                "appconfig", ROLE, DESCRIBE_ALARMS, "*", ACCOUNT, "aws"));
        assertEquals(Decision.DENY, authorizer.authorize(
                "appconfig", ROLE, DESCRIBE_ALARMS, "*", ALARM, ACCOUNT));
        assertEquals(Decision.ALLOW, authorizer.authorizeUnscopedWithoutSourceContext(
                "appconfig", ROLE, DESCRIBE_ALARMS, ACCOUNT, "us-east-1"));
        verify(provider, never()).getResourcePolicies(any(), any());
        verify(scps).effectiveScpLevels(ACCOUNT);
        assertTrue(sessions.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"aws,us-east-1", "aws-cn,cn-north-1", "aws-us-gov,us-gov-west-1"})
    void wildcardRequiresTheOwnerRolePartitionAndCarriesTheRequestedRegion(String partition, String region) {
        String actualRole = ROLE.replace("arn:aws:", "arn:" + partition + ":");
        role.setArn(actualRole);
        role.setAssumeRolePolicyDocument(APPCONFIG_TRUST);
        String policy = """
                {"Statement":{"Effect":"Allow","Action":"cloudwatch:DescribeAlarms","Resource":"*",
                "Condition":{"StringEquals":{"aws:RequestedRegion":"%s","aws:PrincipalArn":"%s",
                "aws:ResourceAccount":"%s"}}}}""".formatted(region, actualRole, ACCOUNT);
        when(iam.resolvePrincipalContext(actualRole)).thenReturn(CallerContext.of(List.of(policy)));
        assertEquals(Decision.ALLOW, authorizer.authorizeUnscopedWithoutSourceContext(
                "appconfig", actualRole, DESCRIBE_ALARMS, ACCOUNT, region));
        assertEquals(Decision.DENY, authorizer.authorizeUnscopedWithoutSourceContext(
                "appconfig", actualRole, DESCRIBE_ALARMS, OTHER, region));
        for (String foreign : List.of("us-east-1", "cn-north-1", "us-gov-west-1")) {
            if (!foreign.equals(region)) {
                assertEquals(Decision.DENY, authorizer.authorizeUnscopedWithoutSourceContext(
                        "appconfig", actualRole, DESCRIBE_ALARMS, ACCOUNT, foreign));
            }
        }
        assertTrue(sessions.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "arn:aws:iam::111122223333:role/other/events",
            "arn:aws:iam:us-east-1:111122223333:role/service-role/events",
            "arn:aws:sts::111122223333:assumed-role/events/session"})
    void neitherEntryPointAcceptsAnUnresolvedOrWrongPathRole(String requested) {
        role.setAssumeRolePolicyDocument(APPCONFIG_TRUST);
        assertEquals(Decision.DENY, authorizer.authorizeWithoutSourceContext(
                "appconfig", requested, DESCRIBE_ALARMS, ALARM, ACCOUNT, "aws", Map.of()));
        assertEquals(Decision.DENY, authorizer.authorizeUnscopedWithoutSourceContext(
                "appconfig", requested, DESCRIBE_ALARMS, ACCOUNT, "us-east-1"));
        verify(iam, never()).resolvePrincipalContext(anyString());
        assertTrue(sessions.isEmpty());
    }

    @Test
    void disabledIamRetainsTheBypassOnBothAlarmEntryPointsWithoutResolvingRoleOrAlarmPolicies() {
        when(config.enforcementEnabled()).thenReturn(false);
        assertEquals(Decision.ALLOW, authorizer.authorizeWithoutSourceContext(
                "appconfig", "missing", DESCRIBE_ALARMS, "missing", ACCOUNT, "aws", Map.of()));
        assertEquals(Decision.ALLOW, authorizer.authorizeUnscopedWithoutSourceContext(
                "appconfig", "missing", DESCRIBE_ALARMS, ACCOUNT, "us-east-1"));
        verifyNoInteractions(iam, provider, scps);
    }

    /** A task's role is passed to {@code ecs-tasks.amazonaws.com}, and a grant conditioned on that service holds for no other. */
    @Test
    void passRoleHoldsOnlyForTheServiceTheGrantNames() {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""");
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":"iam:PassRole","Resource":"*",
                "Condition":{"StringLike":{"iam:PassedToService":"ecs-tasks.amazonaws.com"}}}}""")));
        String passed = "arn:aws:iam::" + ACCOUNT + ":role/web-task";

        assertEquals(Decision.ALLOW, authorizer.authorizePassRole("codedeploy", ROLE, passed,
                "ecs-tasks.amazonaws.com", GROUP, ACCOUNT));
        assertEquals(Decision.DENY, authorizer.authorizePassRole("codedeploy", ROLE, passed,
                "ecs.amazonaws.com", GROUP, ACCOUNT));
        assertEquals(Decision.DENY, authorizer.authorizePassRole("codedeploy", ROLE, "web-task",
                "ecs-tasks.amazonaws.com", GROUP, ACCOUNT));
        assertTrue(sessions.isEmpty());
    }

    @Test
    void passRoleWithEnforcementOffIsAllowedWithoutResolvingTheRole() {
        when(config.enforcementEnabled()).thenReturn(false);
        assertEquals(Decision.ALLOW, authorizer.authorizePassRole("codedeploy", "missing", "missing",
                "ecs-tasks.amazonaws.com", GROUP, ACCOUNT));
        verifyNoInteractions(iam, provider, scps, conditions);
    }

    /** The trust policy the CodeDeploy confused deputy page recommends names the group and the account. */
    @Test
    void aTrustConditionOnTheDeploymentGroupHoldsOnlyForThatGroup() {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole","Condition":{
                "StringEquals":{"aws:SourceAccount":"%s"},
                "StringLike":{"aws:SourceArn":"arn:aws:codedeploy:us-east-1:%s:deploymentgroup:orders/*"}}}}"""
                .formatted(ACCOUNT, ACCOUNT));
        String service = "arn:aws:ecs:us-east-1:" + ACCOUNT + ":service/web/api";
        String other = "arn:aws:codedeploy:us-east-1:" + ACCOUNT + ":deploymentgroup:billing/blue";

        assertEquals(Decision.ALLOW, authorizer.authorizeWithResourceContext("codedeploy", ROLE, "ecs:DescribeServices",
                service, GROUP, ACCOUNT, Map.of()));
        assertEquals(Decision.DENY, authorizer.authorizeWithResourceContext("codedeploy", ROLE, "ecs:DescribeServices",
                service, other, ACCOUNT, Map.of()));
        assertEquals(Decision.DENY, authorizer.authorizeWithResourceContext("codedeploy", ROLE, "ecs:DescribeServices",
                service, GROUP, OTHER, Map.of()));
        assertTrue(sessions.isEmpty());
    }

    /** What the service holds on the resource it acts on, its tags, is in the context the role's policies see. */
    @Test
    void theTagsOfTheResourceTheCallActsOnAreEvaluated() {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""");
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW, """
                {"Statement":{"Effect":"Deny","Action":"ecs:DescribeServices","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}}""")));
        String tagged = "arn:aws:ecs:us-east-1:" + ACCOUNT + ":service/web/api";
        String plain = "arn:aws:ecs:us-east-1:" + ACCOUNT + ":service/web/worker";
        when(conditions.withResourceContext(any(), eq("ecs:DescribeServices"), eq(tagged)))
                .thenReturn(Map.of("aws:ResourceTag/stage", List.of("prod")));

        assertEquals(Decision.DENY, authorizer.authorizeWithResourceContext("codedeploy", ROLE, "ecs:DescribeServices",
                tagged, GROUP, ACCOUNT, Map.of()));
        assertEquals(Decision.ALLOW, authorizer.authorizeWithResourceContext("codedeploy", ROLE, "ecs:DescribeServices",
                plain, GROUP, ACCOUNT, Map.of()));
    }

    /** A call with no resource of its own, such as a describe, is held to the same trust source as one with a resource. */
    @Test
    void anUnscopedCallIsTrustedOnlyFromTheDeploymentGroupTheTrustPolicyNames() {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole","Condition":{
                "StringEquals":{"aws:SourceAccount":"%s"},
                "StringLike":{"aws:SourceArn":"arn:aws:codedeploy:us-east-1:%s:deploymentgroup:orders/*"}}}}"""
                .formatted(ACCOUNT, ACCOUNT));
        String other = "arn:aws:codedeploy:us-east-1:" + ACCOUNT + ":deploymentgroup:billing/blue";
        String action = "elasticloadbalancing:DescribeInstanceHealth";

        assertEquals(Decision.ALLOW, authorizer.authorizeUnscoped("codedeploy", ROLE, action, GROUP, ACCOUNT,
                "us-east-1"));
        assertEquals(Decision.DENY, authorizer.authorizeUnscoped("codedeploy", ROLE, action, other, ACCOUNT,
                "us-east-1"));
        assertEquals(Decision.DENY, authorizer.authorizeUnscoped("codedeploy", ROLE, action, GROUP, OTHER,
                "us-east-1"));
        assertEquals(Decision.DENY, authorizer.authorizeUnscoped("codedeploy", ROLE, action, "orders/blue", ACCOUNT,
                "us-east-1"));
        assertTrue(sessions.isEmpty());
    }

    @Test
    void anUnscopedCallIsRefusedWhenThePolicyDeniesIt() {
        role.setAssumeRolePolicyDocument("""
                {"Statement":{"Effect":"Allow","Principal":{"Service":"codedeploy.amazonaws.com"},
                "Action":"sts:AssumeRole"}}""");
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ALLOW, """
                {"Statement":{"Effect":"Deny","Action":"elasticloadbalancing:DescribeInstanceHealth","Resource":"*"}}""")));

        assertEquals(Decision.DENY, authorizer.authorizeUnscoped("codedeploy", ROLE,
                "elasticloadbalancing:DescribeInstanceHealth", GROUP, ACCOUNT, "us-east-1"));
        assertEquals(Decision.ALLOW, authorizer.authorizeUnscoped("codedeploy", ROLE,
                "elasticloadbalancing:DescribeLoadBalancers", GROUP, ACCOUNT, "us-east-1"));
    }

    @Test
    void anUnscopedCallWithEnforcementOffIsAllowedWithoutResolvingTheRole() {
        when(config.enforcementEnabled()).thenReturn(false);

        assertEquals(Decision.ALLOW, authorizer.authorizeUnscoped("codedeploy", "missing", "ecs:DescribeServices",
                GROUP, ACCOUNT, "us-east-1"));
        verifyNoInteractions(iam, provider, scps, conditions);
    }

    @Test
    void aRoleIsMissingWhenIamHoldsNoRoleWithThatArnInTheAccountOfTheResource() {
        assertFalse(authorizer.roleMissing(ROLE, ACCOUNT));
        assertTrue(authorizer.roleMissing("arn:aws:iam::" + ACCOUNT + ":role/service-role/gone", ACCOUNT));
        assertTrue(authorizer.roleMissing("arn:aws:iam::" + ACCOUNT + ":role/events", ACCOUNT));
        assertTrue(authorizer.roleMissing("arn:aws:iam::" + ACCOUNT + ":user/events", ACCOUNT));
        assertTrue(authorizer.roleMissing("arn:aws:s3:::events", ACCOUNT));
        assertTrue(authorizer.roleMissing("events", ACCOUNT));
        assertTrue(authorizer.roleMissing("", ACCOUNT));
        assertTrue(authorizer.roleMissing(" ", ACCOUNT));
        assertTrue(authorizer.roleMissing(null, ACCOUNT));
        assertTrue(sessions.isEmpty());
    }

    @Test
    void aRoleOfAnotherAccountIsNeverLookedUpNorReportedMissing() {
        String otherAccount = "999988887777";
        String existing = "arn:aws:iam::" + otherAccount + ":role/service-role/events";
        String absent = "arn:aws:iam::" + otherAccount + ":role/service-role/gone";
        when(iam.findRole(otherAccount, "events")).thenReturn(Optional.of(role));

        assertFalse(authorizer.roleMissing(existing, ACCOUNT));
        assertFalse(authorizer.roleMissing(absent, ACCOUNT));
        verify(iam, never()).findRole(eq(otherAccount), anyString());
    }

    /** The ARN of a document of AWS's own names no account, and a bucket's names none for any bucket. */
    @Test
    void aResourceOfNoNamedAccountIsDecidedByTheRolesPoliciesAndAnotherAccountsBucketIsNot() {
        String document = "arn:aws:ssm:us-east-1::document/AWS-RunShellScript";
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":{"Effect":"Allow","Action":["ssm:SendCommand","s3:PutObject"],
                "Resource":["%s","%s"]}}""".formatted(document, OBJECT))));

        assertEquals(Decision.ALLOW, authorizer.authorize("events", ROLE, "ssm:SendCommand", document, RULE, ACCOUNT));
        assertEquals(Decision.DENY, authorizer.authorize("events", ROLE, "ssm:SendCommand",
                document.replace("Shell", "PowerShell"), RULE, ACCOUNT));

        for (String owner : List.of(ACCOUNT, OTHER)) {
            when(provider.getResourcePolicies("s3", "s3:PutObject", OBJECT))
                    .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(null, owner)));
            assertEquals(owner.equals(ACCOUNT) ? Decision.ALLOW : Decision.DENY,
                    authorizer.authorize("events", ROLE, "s3:PutObject", OBJECT, RULE, ACCOUNT), owner);
        }
    }

    /** A Deny that spares every caller without a permissions boundary: no list can name a service's own session. */
    private void denyExceptEveryone() {
        String policy = """
                {"Statement":{"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"%s",
                "NotPrincipal":{"AWS":"*"}}}""".formatted(FUNCTION);
        when(provider.getResourcePolicies("lambda", FUNCTION))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(policy, ACCOUNT)));
    }

    private void resourceGrant(String target, String permitted, String effect) {
        String policy = """
                {"Statement":{"Effect":"%s","Action":"lambda:InvokeFunction",
                "Resource":"%s","Principal":{"AWS":"%s"}}}""".formatted(effect, permitted, ROLE);
        when(provider.getResourcePolicies("lambda", target))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(policy, OTHER)));
    }
}
