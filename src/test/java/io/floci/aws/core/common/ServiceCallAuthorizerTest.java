package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.lambda.LambdaLayerPolicyService;
import io.floci.aws.services.lambda.LambdaResourcePolicyProvider;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.testing.KmsKeyFixtures;
import io.floci.aws.testutil.LogCapture;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServiceCallAuthorizerTest {

    private static final String OWNER = "111122223333";
    private static final String OTHER = "444455556666";
    private static final String TOPIC = "arn:aws:sns:us-east-1:" + OWNER + ":events";
    private static final String CONFIG_SET = "arn:aws:ses:us-east-1:" + OWNER + ":configuration-set/my-set";

    /** The topic policy the SES Developer Guide gives for an SNS event destination. */
    private static final String SES_GUIDE_POLICY = """
            {"Version":"2012-10-17","Id":"notification-policy","Statement":[{
              "Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},"Action":"sns:Publish",
              "Resource":"%s",
              "Condition":{"StringEquals":{"AWS:SourceAccount":"%s","AWS:SourceArn":"%s"}}}]}"""
            .formatted(TOPIC, OWNER, CONFIG_SET);

    /** The policy a new topic starts with. */
    private static final String DEFAULT_TOPIC_POLICY = """
            {"Version":"2008-10-17","Id":"__default_policy_ID","Statement":[{
              "Sid":"__default_statement_ID","Effect":"Allow","Principal":{"AWS":"*"},
              "Action":["SNS:GetTopicAttributes","SNS:SetTopicAttributes","SNS:AddPermission",
                "SNS:RemovePermission","SNS:DeleteTopic","SNS:Subscribe","SNS:ListSubscriptionsByTopic",
                "SNS:Publish"],
              "Resource":"%s","Condition":{"StringEquals":{"AWS:SourceOwner":"%s"}}}]}"""
            .formatted(TOPIC, OWNER);

    private EmulatorConfig.IamServiceConfig iamConfig;
    private final List<ResourcePolicyProvider> providers = new ArrayList<>();
    private final List<String> scopesAsked = new ArrayList<>();
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    @SuppressWarnings("unchecked")
    private final Instance<ResourcePolicyProvider> instance = mock(Instance.class);
    private ServiceCallAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        when(instance.isUnsatisfied()).thenAnswer(invocation -> providers.isEmpty());
        when(instance.iterator()).thenAnswer(invocation -> providers.iterator());
        authorizer = authorizer();
    }

    private ServiceCallAuthorizer authorizer() {
        return new ServiceCallAuthorizer(config, new IamPolicyEvaluator(JacksonConfig.jsonMapper()), instance);
    }

    private void topicPolicy(String policy) {
        providers.add((scope, arn) -> {
            scopesAsked.add(scope);
            return TOPIC.equals(arn) ? List.of(new ResourcePolicyProvider.ResourcePolicy(policy, OWNER)) : List.of();
        });
    }

    private Decision sesPublish(String sourceArn, String sourceAccount) {
        return authorizer.authorize("ses", "sns:Publish", TOPIC, sourceArn, sourceAccount);
    }

    @Test
    void withEnforcementOffEveryCallIsAllowed() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);

        assertEquals(Decision.ALLOW, sesPublish(CONFIG_SET, OWNER));
        assertFalse(authorizer.enforces());
    }

    @Test
    void theSesGuidesTopicPolicyAdmitsTheConfigurationSetItNames() {
        topicPolicy(SES_GUIDE_POLICY);

        assertEquals(Decision.ALLOW, sesPublish(CONFIG_SET, OWNER));
        assertEquals(List.of("sns"), scopesAsked);
    }

    @Test
    void aGrantNamingOneConfigurationSetDoesNotAdmitAnother() {
        topicPolicy(SES_GUIDE_POLICY);

        assertEquals(Decision.DENY,
                sesPublish("arn:aws:ses:us-east-1:" + OWNER + ":configuration-set/other-set", OWNER));
        assertEquals(Decision.DENY,
                sesPublish("arn:aws:ses:us-east-1:" + OTHER + ":configuration-set/my-set", OTHER));
    }

    @Test
    void aGrantToAnotherServiceDoesNotAdmitSes() {
        topicPolicy(SES_GUIDE_POLICY.replace("ses.amazonaws.com", "s3.amazonaws.com"));

        assertEquals(Decision.DENY, sesPublish(CONFIG_SET, OWNER));
    }

    @Test
    void theDefaultTopicPolicyAdmitsAServiceActingForTheOwnersAccountOnly() {
        topicPolicy(DEFAULT_TOPIC_POLICY);

        assertEquals(Decision.ALLOW, sesPublish(CONFIG_SET, OWNER));
        assertEquals(Decision.DENY,
                sesPublish("arn:aws:ses:us-east-1:" + OTHER + ":configuration-set/my-set", OTHER));
    }

    @Test
    void theDefaultTopicPolicyAdmitsNoServiceThatSetsOnlySourceAccount() {
        topicPolicy(DEFAULT_TOPIC_POLICY);

        assertEquals(Decision.DENY,
                authorizer.authorize("s3", "sns:Publish", TOPIC, "arn:aws:s3:::bucket", OWNER));
    }

    @Test
    void theKeysTheTargetAddsReachThePolicy() {
        String object = "arn:aws:s3:::code/app.zip";
        String function = "arn:aws:lambda:us-east-1:" + OWNER + ":function:handler:1";
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"lambda.amazonaws.com"},"Action":"s3:GetObjectVersion","Resource":"%s",
                  "Condition":{"StringEquals":{"s3:VersionId":"v2","s3:ResourceAccount":"%s"}}}]}""".formatted(object, OWNER);
        providers.add((scope, arn) -> object.equals(arn)
                ? List.of(new ResourcePolicyProvider.ResourcePolicy(policy, OWNER)) : List.of());

        assertEquals(Decision.ALLOW, authorizer.authorize("lambda", "s3:GetObjectVersion", object, function, OWNER,
                S3ObjectActions.versionConditions("s3:GetObjectVersion", "v2")));
        assertEquals(Decision.DENY, authorizer.authorize("lambda", "s3:GetObjectVersion", object, function, OWNER,
                S3ObjectActions.versionConditions("s3:GetObjectVersion", "v1")));
        assertEquals(Decision.DENY, authorizer.authorize("lambda", "s3:GetObjectVersion", object, function, OWNER));
    }

    private static final String ALLOW_ONLY_OVER_TLS = """
            {"Version":"2012-10-17","Statement":[{
              "Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},"Action":"sns:Publish",
              "Resource":"%s","Condition":{"Bool":{"aws:SecureTransport":"true"}}}]}""".formatted(TOPIC);

    private static final String DENY_PLAIN_TRANSPORT = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},"Action":"sns:Publish","Resource":"%s"},
              {"Effect":"Deny","Principal":"*","Action":"sns:Publish","Resource":"%s",
               "Condition":{"BoolIfExists":{"aws:SecureTransport":"false"}}}]}""".formatted(TOPIC, TOPIC);

    @Test
    void anAllowOnSecureTransportAdmitsAServicesOwnCall() {
        topicPolicy(ALLOW_ONLY_OVER_TLS);

        assertEquals(Decision.ALLOW, sesPublish(CONFIG_SET, OWNER));
    }

    @Test
    void aDenyOfRequestsNotSentOverTlsDoesNotRefuseAServicesOwnCall() {
        topicPolicy(DENY_PLAIN_TRANSPORT);

        assertEquals(Decision.ALLOW, sesPublish(CONFIG_SET, OWNER));
    }

    @Test
    void aRequestSentWithoutTlsIsRefusedWhateverTheServiceDefaultsTo() {
        Map<String, List<String>> plain = Map.of("aws:SecureTransport", List.of("false"));

        topicPolicy(ALLOW_ONLY_OVER_TLS);
        assertEquals(Decision.DENY, authorizer.authorize("ses", "sns:Publish", TOPIC, CONFIG_SET, OWNER, plain));
        providers.clear();
        topicPolicy(DENY_PLAIN_TRANSPORT);
        assertEquals(Decision.DENY, authorizer.authorize("ses", "sns:Publish", TOPIC, CONFIG_SET, OWNER, plain));
    }

    @Test
    void aServiceCallOmitsResourceAccountWhenItsActionDoesNotListTheKey() {
        String resource = "arn:aws:s3:us-east-1:" + OWNER + ":accesspoint/reports";
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"lambda.amazonaws.com"},"Action":"s3:*","Resource":"*",
                  "Condition":{"Null":{"s3:ResourceAccount":"true"}}}]}""";
        providers.add((scope, arn) -> List.of(new ResourcePolicyProvider.ResourcePolicy(policy, OWNER)));

        assertEquals(Decision.ALLOW,
                authorizer.authorize("lambda", "s3:PutAccessPointPublicAccessBlock", resource, null, OWNER));
        assertEquals(Decision.DENY, authorizer.authorize("lambda", "s3:GetObject", resource, null, OWNER));
    }

    @Test
    void aDenyInTheTopicPolicyWins() {
        topicPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},"Action":"sns:Publish","Resource":"%1$s"},
                  {"Effect":"Deny","Principal":"*","Action":"sns:Publish","Resource":"%1$s",
                   "Condition":{"StringEquals":{"aws:PrincipalServiceName":"ses.amazonaws.com"}}}]}"""
                .formatted(TOPIC));

        assertEquals(Decision.DENY, sesPublish(CONFIG_SET, OWNER));
    }

    @Test
    void aTargetWithNoPolicyIsRefused() {
        assertEquals(Decision.DENY, sesPublish(CONFIG_SET, OWNER));

        topicPolicy(null);
        assertEquals(Decision.DENY, sesPublish(CONFIG_SET, OWNER));
    }

    @Test
    void aGrantConditionedOnAnIamPrincipalDoesNotMatchAServiceCall() {
        topicPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"*"},"Action":"sns:Publish","Resource":"%s",
                   "Condition":{"StringLike":{"aws:PrincipalArn":"*"}}}]}""".formatted(TOPIC));

        assertEquals(Decision.DENY, sesPublish(CONFIG_SET, OWNER));
    }

    // Elastic Load Balancing's account in us-east-1, which the ALB guide's legacy bucket policy grants.
    private static final String ELB_ACCOUNT = "arn:aws:iam::127311923021:root";
    private static final String LOG_KEY = "arn:aws:s3:::logs/AWSLogs/" + OWNER + "/ELBAccessLogTestFile";
    private static final String LOAD_BALANCER =
            "arn:aws:elasticloadbalancing:us-east-1:" + OWNER + ":loadbalancer/app/my-lb/50dc6c495c0c9188";

    private void bucketPolicy(String principal) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":%s,"Action":"s3:PutObject",
                  "Resource":"arn:aws:s3:::logs/AWSLogs/%s/*"}]}""".formatted(principal, OWNER);
        providers.add((scope, arn) -> arn.startsWith("arn:aws:s3:::logs/")
                ? List.of(new ResourcePolicyProvider.ResourcePolicy(policy, OWNER)) : List.of());
    }

    @Test
    void aBucketPolicyGrantingTheElbAccountAdmitsItOnly() {
        bucketPolicy("{\"AWS\":\"" + ELB_ACCOUNT + "\"}");

        assertEquals(List.of(), LogCapture.formattedFromThisThread(ServiceCallAuthorizer.class, () -> {
            assertEquals(Decision.DENY, authorizer.decide("logdelivery.elasticloadbalancing", "s3:PutObject", LOG_KEY,
                    LOAD_BALANCER, OWNER, Map.of()));
            assertEquals(Decision.DENY, authorizer.authorizeAccount("arn:aws:iam::033677994240:root", "s3:PutObject",
                    LOG_KEY, LOAD_BALANCER, OWNER));
        }), "another principal may still be let in");
        assertEquals(Decision.ALLOW,
                authorizer.authorizeAccount(ELB_ACCOUNT, "s3:PutObject", LOG_KEY, LOAD_BALANCER, OWNER));
        assertEquals(Decision.DENY,
                authorizer.authorize("logdelivery.elasticloadbalancing", "s3:PutObject", LOG_KEY, LOAD_BALANCER,
                        OWNER));
    }

    @Test
    void aBucketPolicyGrantingTheLogDeliveryServiceDoesNotAdmitTheElbAccount() {
        bucketPolicy("{\"Service\":\"logdelivery.elasticloadbalancing.amazonaws.com\"}");

        assertEquals(Decision.ALLOW,
                authorizer.authorize("logdelivery.elasticloadbalancing", "s3:PutObject", LOG_KEY, LOAD_BALANCER,
                        OWNER));
        assertEquals(Decision.DENY,
                authorizer.authorizeAccount(ELB_ACCOUNT, "s3:PutObject", LOG_KEY, LOAD_BALANCER, OWNER));
    }

    @Test
    void anAccountCallIsSentOverTls() {
        String allowedOverTls = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::logs/AWSLogs/%s/*","Condition":{"Bool":{"aws:SecureTransport":"true"}}},
                  {"Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"arn:aws:s3:::logs/AWSLogs/%s/*",
                   "Condition":{"BoolIfExists":{"aws:SecureTransport":"false"}}}]}"""
                .formatted(ELB_ACCOUNT, OWNER, OWNER);
        providers.add((scope, arn) -> arn.startsWith("arn:aws:s3:::logs/")
                ? List.of(new ResourcePolicyProvider.ResourcePolicy(allowedOverTls, OWNER)) : List.of());

        assertEquals(Decision.ALLOW,
                authorizer.authorizeAccount(ELB_ACCOUNT, "s3:PutObject", LOG_KEY, LOAD_BALANCER, OWNER));
    }

    /**
     * The logs bucket in {@code region}, or in one not known when null, its policy the {@code statements}, and an
     * authorizer for it: one keeps the providers it has asked, which are fixed while Floci runs.
     */
    private void logsBucket(String region, String... statements) {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
        providers.clear();
        providers.add(new ResourcePolicyProvider() {
            @Override
            public List<ResourcePolicy> getResourcePolicies(String scope, String arn) {
                return arn.startsWith("arn:aws:s3:::logs/") ? List.of(new ResourcePolicy(policy, OWNER)) : List.of();
            }

            @Override
            public String resourceRegion(String scope, String arn) {
                return region;
            }
        });
        authorizer = authorizer();
    }

    private static String logStatement(String effect, String principal, String region) {
        return """
                {"Effect":"%s","Principal":%s,"Action":"s3:PutObject","Resource":"arn:aws:s3:::logs/*"%s}"""
                .formatted(effect, principal, region == null ? ""
                        : ",\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"" + region + "\"}}");
    }

    /** What Elastic Load Balancing may write to the logs bucket: as its log delivery service, or as its account. */
    private List<Decision> logWrites(String sourceArn) {
        return List.of(authorizer.authorize("logdelivery.elasticloadbalancing", "s3:PutObject", LOG_KEY, sourceArn,
                        OWNER),
                authorizer.authorizeAccount(ELB_ACCOUNT, "s3:PutObject", LOG_KEY, sourceArn, OWNER));
    }

    private static final String LOG_WRITERS =
            "{\"Service\":\"logdelivery.elasticloadbalancing.amazonaws.com\",\"AWS\":\"" + ELB_ACCOUNT + "\"}";
    private static final List<Decision> ALLOWED = List.of(Decision.ALLOW, Decision.ALLOW);
    private static final List<Decision> DENIED = List.of(Decision.DENY, Decision.DENY);

    @Test
    void aBucketPolicyDeniesTheRegionAServiceWritesIn() {
        String allow = logStatement("Allow", LOG_WRITERS, null);

        logsBucket(null, allow, logStatement("Deny", "\"*\"", "us-east-1"));
        assertEquals(DENIED, logWrites(LOAD_BALANCER));
        logsBucket("eu-west-1", allow, logStatement("Deny", "\"*\"", "eu-west-1"));
        assertEquals(DENIED, logWrites(LOAD_BALANCER));
        logsBucket("eu-west-1", allow, logStatement("Deny", "\"*\"", "us-east-1"));
        assertEquals(ALLOWED, logWrites(LOAD_BALANCER), "the Region of the bucket is the one called");
    }

    @Test
    void aBucketPolicyAllowsTheRegionAServiceWritesIn() {
        logsBucket(null, logStatement("Allow", LOG_WRITERS, "us-east-1"));
        assertEquals(ALLOWED, logWrites(LOAD_BALANCER));
        logsBucket("eu-west-1", logStatement("Allow", LOG_WRITERS, "eu-west-1"));
        assertEquals(ALLOWED, logWrites(LOAD_BALANCER));
        logsBucket("eu-west-1", logStatement("Allow", LOG_WRITERS, "us-east-1"));
        assertEquals(DENIED, logWrites(LOAD_BALANCER));
    }

    @Test
    void aWriteInARegionThatIsNotKnownIsDenied() {
        logsBucket(null, logStatement("Allow", LOG_WRITERS, null));

        assertEquals(DENIED, logWrites(null));
        assertEquals(DENIED, logWrites("arn:aws:s3:::source"));
        assertEquals(Decision.ALLOW, authorizer.authorize("logdelivery.elasticloadbalancing", "s3:PutObject", LOG_KEY,
                null, OWNER, IamConditionContextResolver.regionCalledContext("us-east-1")));
    }

    @Test
    void anAccountCallWithEnforcementOffIsAllowed() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);

        assertEquals(Decision.ALLOW,
                authorizer.authorizeAccount(ELB_ACCOUNT, "s3:PutObject", LOG_KEY, LOAD_BALANCER, OWNER));
    }

    /**
     * For an alias or version ARN the Lambda provider returns every statement of the function, and each statement's
     * Resource scopes it, as AddPermission --qualifier records it. A grant to S3 on the function does not
     * cover an alias or a version, and one on an alias covers that alias only (Lambda Developer Guide, "Referencing
     * functions in the Resource section of policies").
     */
    @Test
    void aFunctionGrantToS3CoversOnlyTheQualifierItWasAddedFor() {
        String function = "arn:aws:lambda:us-east-1:" + OWNER + ":function:handler";
        String alias = function + ":live";
        String bucket = "arn:aws:s3:::uploads";
        List<Map<String, Object>> statements = new ArrayList<>();
        LambdaService lambda = mock(LambdaService.class);
        when(lambda.policyStatements(OWNER, "us-east-1", "handler")).thenAnswer(invocation -> List.copyOf(statements));
        providers.add(new LambdaResourcePolicyProvider(lambda, mock(LambdaLayerPolicyService.class),
                JacksonConfig.jsonMapper()));

        statements.add(s3InvokeGrant("function", function, bucket));
        assertEquals(Decision.ALLOW, s3Invoke(function, bucket));
        assertEquals(Decision.DENY, s3Invoke(alias, bucket), "a grant on the function does not cover its alias");
        assertEquals(Decision.DENY, s3Invoke(function + ":1", bucket), "nor one of its versions");

        statements.clear();
        statements.add(s3InvokeGrant("alias", alias, bucket));
        assertEquals(Decision.ALLOW, s3Invoke(alias, bucket));
        assertEquals(Decision.DENY, s3Invoke(function, bucket), "a grant on the alias does not cover the function");
        assertEquals(Decision.DENY, s3Invoke(function + ":other", bucket), "nor another alias");
        assertEquals(Decision.DENY, s3Invoke(alias, "arn:aws:s3:::elsewhere"), "nor another bucket");
    }

    /** The statement {@code AddPermission} records for S3: the service principal, the bucket and its owner. */
    private static Map<String, Object> s3InvokeGrant(String sid, String resource, String bucket) {
        return Map.of("Sid", sid, "Effect", "Allow", "Principal", Map.of("Service", "s3.amazonaws.com"),
                "Action", "lambda:InvokeFunction", "Resource", resource,
                "Condition", Map.of("ArnLike", Map.of("AWS:SourceArn", bucket),
                        "StringEquals", Map.of("AWS:SourceAccount", OWNER)));
    }

    private Decision s3Invoke(String functionArn, String bucket) {
        return authorizer.authorize("s3", "lambda:InvokeFunction", functionArn, bucket, OWNER);
    }

    // The AMP user guide's alert manager page: "To use an SNS topic from a non-opt-in Region (such as us-east-1) with
    // an opt-in Region (such as af-south-1), you need to use the Regional service principal format."
    private static final String CAPE_TOWN_WORKSPACE = "arn:aws:aps:af-south-1:" + OWNER + ":workspace/ws-cape-town";
    private static final String VIRGINIA_WORKSPACE = "arn:aws:aps:us-east-1:" + OWNER + ":workspace/ws-virginia";
    private static final String CAPE_TOWN_TOPIC = "arn:aws:sns:af-south-1:" + OWNER + ":alerts";

    private void alertManagerTopicPolicy(String principal) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                  "Action":["sns:Publish","sns:GetTopicAttributes"],"Resource":"arn:aws:sns:*:%s:*",
                  "Condition":{"StringEquals":{"AWS:SourceAccount":"%s"}}}]}""".formatted(principal, OWNER, OWNER);
        providers.add((scope, arn) -> arn.startsWith("arn:aws:sns:")
                ? List.of(new ResourcePolicyProvider.ResourcePolicy(policy, OWNER)) : List.of());
    }

    private Decision alertManagerPublish(String workspace, String topic) {
        return authorizer.authorize("aps", "sns:Publish", topic, workspace, OWNER);
    }

    @Test
    void aWorkspaceInAnOptInRegionPublishesToATopicInAnotherRegionAsItsRegionalPrincipal() {
        alertManagerTopicPolicy("af-south-1.aps.amazonaws.com");

        assertEquals(Decision.ALLOW, alertManagerPublish(CAPE_TOWN_WORKSPACE, TOPIC));
        assertEquals(Decision.DENY, alertManagerPublish(VIRGINIA_WORKSPACE, TOPIC));
        assertEquals(Decision.DENY, alertManagerPublish(CAPE_TOWN_WORKSPACE, CAPE_TOWN_TOPIC));
    }

    @Test
    void aTopicPolicyAllowingTheGlobalPrincipalAdmitsAWorkspaceInItsOwnRegionOrANonOptInOne() {
        alertManagerTopicPolicy("aps.amazonaws.com");

        assertEquals(Decision.ALLOW, alertManagerPublish(CAPE_TOWN_WORKSPACE, CAPE_TOWN_TOPIC));
        assertEquals(Decision.ALLOW, alertManagerPublish(VIRGINIA_WORKSPACE, TOPIC));
        assertEquals(Decision.ALLOW, alertManagerPublish(VIRGINIA_WORKSPACE, CAPE_TOWN_TOPIC));
        assertEquals(Decision.DENY, alertManagerPublish(CAPE_TOWN_WORKSPACE, TOPIC));
    }

    @Test
    void aServiceTheGuidesGiveNoRegionalPrincipalOrACallNamingNoRegionKeepsTheGlobalPrincipal() {
        assertEquals("af-south-1.aps.amazonaws.com",
                ServiceCallAuthorizer.principalOf("aps", CAPE_TOWN_WORKSPACE, TOPIC));
        assertEquals("ses.amazonaws.com", ServiceCallAuthorizer.principalOf("ses",
                "arn:aws:ses:af-south-1:" + OWNER + ":configuration-set/my-set", TOPIC));
        assertEquals("aps.amazonaws.com", ServiceCallAuthorizer.principalOf("aps", CAPE_TOWN_WORKSPACE, LOG_KEY));
        assertEquals("aps.amazonaws.com", ServiceCallAuthorizer.principalOf("aps", null, TOPIC));
    }

    @Test
    void aClusterInAnOptInRegionLogsToABucketAsItsRegionalPrincipalWhateverTheBucketsRegion() {
        String object = "arn:aws:s3:::audit-logs/AWSLogs/log.gz";
        assertEquals("redshift.af-south-1.amazonaws.com", ServiceCallAuthorizer.principalOf("redshift",
                "arn:aws:redshift:af-south-1:" + OWNER + ":cluster:my-cluster", object));
        assertEquals("redshift.amazonaws.com", ServiceCallAuthorizer.principalOf("redshift",
                "arn:aws:redshift:us-east-1:" + OWNER + ":cluster:my-cluster", object));
        assertEquals("redshift.amazonaws.com", ServiceCallAuthorizer.principalOf("redshift",
                "arn:aws:redshift:af-south-1:" + OWNER + ":cluster:my-cluster", TOPIC));
    }

    @Test
    void aClustersRegionalPrincipalIsAnotherFormOfItsGlobalOneWhereNoGuideRequiresIt() {
        alertManagerTopicPolicy("redshift.af-south-1.amazonaws.com");

        assertEquals(Decision.ALLOW, authorizer.authorize("redshift", "sns:Publish", TOPIC,
                "arn:aws:redshift:af-south-1:" + OWNER + ":cluster:my-cluster", OWNER));
    }

    private static final String KEY = "arn:aws:kms:eu-west-1:" + OWNER + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String WORKSPACE = "arn:aws:aps:eu-west-1:" + OWNER + ":workspace/ws-1";

    @Test
    void aGrantNamingAServicePrincipalAllowsItsOwnCallsOnTheKeyThatThePolicyDoesNot() {
        providers.add(KmsKeyFixtures.keyWithGrant(KEY, OWNER, KmsKeyFixtures.defaultPolicy(OWNER),
                "aps.eu-west-1.amazonaws.com", List.of("GenerateDataKey", "Decrypt")));

        assertEquals(Decision.ALLOW, authorizer.authorize("aps", "kms:GenerateDataKey", KEY, null, null));
        assertEquals(Decision.ALLOW, authorizer.authorize("aps", "kms:Decrypt", KEY, null, null));
        assertEquals(Decision.DENY, authorizer.authorize("aps", "kms:ReEncryptFrom", KEY, null, null));
        assertEquals(Decision.DENY, authorizer.authorize("ses", "kms:Decrypt", KEY, null, null));
    }

    @Test
    void anExplicitDenyInTheKeyPolicyRefusesTheServiceWhatItsGrantAllows() {
        providers.add(KmsKeyFixtures.keyWithGrant(KEY, OWNER, KmsKeyFixtures.denying(OWNER, "aps.amazonaws.com",
                "kms:Decrypt", "aws:aps:arn", WORKSPACE), "aps.eu-west-1.amazonaws.com",
                List.of("GenerateDataKey", "Decrypt")));

        assertEquals(Decision.DENY, authorizer.authorize("aps", "kms:Decrypt", KEY, null, null,
                Map.of("kms:EncryptionContext:aws:aps:arn", List.of(WORKSPACE))));
        assertEquals(Decision.ALLOW, authorizer.authorize("aps", "kms:Decrypt", KEY, null, null, Map.of(
                "kms:EncryptionContext:aws:aps:arn", List.of("arn:aws:aps:eu-west-1:" + OWNER + ":workspace/ws-2"))));
        assertEquals(Decision.ALLOW, authorizer.authorize("aps", "kms:GenerateDataKey", KEY, null, null));
    }
}
