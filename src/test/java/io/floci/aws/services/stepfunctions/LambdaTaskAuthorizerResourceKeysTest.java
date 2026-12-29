package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3StoredResourceArns;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A task's call as the state machine's role is decided with the condition keys its resource gives the same call made
 * directly ({@link IamConditionContextResolver#withResourceContext}), read from the generated request-resources table
 * and the stores of the service holding the resource: a Deny on a tag of the resource refuses the task as it refuses
 * the role's own request, and an Allow on a tag allows a task whose resource carries it.
 */
class LambdaTaskAuthorizerResourceKeysTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/service-role/sfn-exec";
    private static final String STATE_MACHINE = "arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:orders";
    private static final String DENIED = "Task.AccessDeniedException";
    private static final String STATES_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
              "Principal":{"Service":"states.amazonaws.com"}}]}""";
    private static final String EXPLICIT_DENY = "with an explicit deny in an identity-based policy";
    private static final String NO_ALLOW = "because no identity-based policy allows the ";

    private static final String BUCKET = "arn:aws:s3:::orders";
    private static final String OBJECT = BUCKET + "/key.txt";
    private static final String FUNCTION = "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:worker";

    @TempDir
    Path directory;

    static Stream<Arguments> mappedServices() {
        return Stream.of(
                Arguments.of("sqs", "sqs:SendMessage", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":orders"),
                Arguments.of("sns", "sns:Publish", "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":orders"),
                Arguments.of("dynamodb", "dynamodb:PutItem",
                        "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/orders"));
    }

    @ParameterizedTest
    @MethodSource("mappedServices")
    void aDenyOnAResourceTagRefusesTheTaskAsItRefusesTheRolesOwnRequest(String namespace, String action,
                                                                         String resource) {
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(allow(action), condition("Deny", action, "aws:ResourceTag/env", "prod")),
                tagged(namespace, resource, Map.of("env", "prod")));

        AslExecutor.FailStateException refused = refused(authorizer, action, resource);

        assertEquals(DENIED, refused.error);
        assertTrue(refused.cause.contains(EXPLICIT_DENY), refused.cause);
        assertTrue(refused.cause.contains(resource), refused.cause);
    }

    @ParameterizedTest
    @MethodSource("mappedServices")
    void aDenyOnATagTheResourceDoesNotCarryLeavesTheTaskAllowed(String namespace, String action, String resource) {
        List<String> policies = List.of(allow(action), condition("Deny", action, "aws:ResourceTag/env", "prod"));

        authorize(authorizer(policies, tagged(namespace, resource, Map.of("env", "dev"))), action, resource);
        authorize(authorizer(policies, tagged(namespace, resource, Map.of())), action, resource);
    }

    @ParameterizedTest
    @MethodSource("mappedServices")
    void anAllowOnAResourceTagAllowsATaskWhoseResourceCarriesIt(String namespace, String action, String resource) {
        List<String> policies = List.of(condition("Allow", action, "aws:ResourceTag/env", "dev"));

        authorize(authorizer(policies, tagged(namespace, resource, Map.of("env", "dev"))), action, resource);
        AslExecutor.FailStateException other = refused(
                authorizer(policies, tagged(namespace, resource, Map.of("env", "prod"))), action, resource);
        AslExecutor.FailStateException untagged = refused(
                authorizer(policies, tagged(namespace, resource, Map.of())), action, resource);

        assertTrue(other.cause.contains(NO_ALLOW + action), other.cause);
        assertTrue(untagged.cause.contains(NO_ALLOW + action), untagged.cause);
    }

    @ParameterizedTest
    @MethodSource("mappedServices")
    void theKeysTheTaskGivesTheCallStayWithTheKeysItsResourceGives(String namespace, String action,
                                                                     String resource) {
        String both = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/env":"dev","aws:RequestTag/team":"blue"}}}]}"""
                .formatted(action);
        LambdaTaskAuthorizer authorizer = authorizer(List.of(both), tagged(namespace, resource, Map.of("env", "dev")));

        authorizer.authorize(machine(), null, DENIED, List.of(new Permission(action, resource,
                Map.of("aws:RequestTag/team", List.of("blue")))));
        assertThrows(AslExecutor.FailStateException.class, () -> authorizer.authorize(machine(), null, DENIED,
                List.of(new Permission(action, resource, Map.of("aws:RequestTag/team", List.of("red"))))));
    }

    @Test
    void aDenyOnAResourceTagRefusesALambdaTasksInvocation() {
        String action = "lambda:InvokeFunction";
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(allow(action), condition("Deny", action, "aws:ResourceTag/env", "prod")),
                tagged("lambda", FUNCTION, Map.of("env", "prod")));

        Optional<String> refusal = authorizer.refusal(ROLE, FUNCTION);

        assertTrue(refusal.orElseThrow().contains(EXPLICIT_DENY), refusal.toString());
        assertEquals(Optional.empty(), authorizer(List.of(allow(action),
                condition("Deny", action, "aws:ResourceTag/env", "prod")),
                tagged("lambda", FUNCTION, Map.of("env", "dev"))).refusal(ROLE, FUNCTION));
    }

    @Test
    void aDenyOnAResourceTagRefusesTheCallThatCancelsATasksJob() {
        String action = "states:StopExecution";
        String execution = "arn:aws:states:" + REGION + ":" + ACCOUNT + ":execution:child:run-1";
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(allow(action), condition("Deny", action, "aws:ResourceTag/env", "prod")),
                tagged("states", execution, Map.of("env", "prod")));

        Optional<String> refusal = authorizer.cancelRefusal(machine(), null, List.of(new Permission(action, execution)));

        assertTrue(refusal.orElseThrow().contains(EXPLICIT_DENY), refusal.toString());
    }

    @Test
    void aResourceWhoseKeysCannotBeReadRefusesTheTask() {
        String action = "sqs:SendMessage";
        String queue = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":orders";
        StoredResourceArns unreadable = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "sqs";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                throw new IllegalStateException("the queue store cannot be read");
            }
        };

        AslExecutor.FailStateException refused = refused(authorizer(List.of(allow(action)), unreadable), action, queue);

        assertEquals(DENIED, refused.error);
        assertTrue(refused.cause.contains(NO_ALLOW + action), refused.cause);
    }

    @Test
    void aDenyOnTheTagOfAnObjectsBucketRefusesAnObjectWriteOnceAbacIsEnabled() {
        S3Service s3 = bucketTagged("prod");
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(allow("s3:PutObject"), condition("Deny", "s3:PutObject", "aws:ResourceTag/env", "prod")),
                new S3StoredResourceArns(s3));

        authorize(authorizer, "s3:PutObject", OBJECT);
        s3.putBucketAbac("orders", "Enabled");
        AslExecutor.FailStateException refused = refused(authorizer, "s3:PutObject", OBJECT);
        s3.putBucketAbac("orders", "Disabled");
        authorize(authorizer, "s3:PutObject", OBJECT);

        assertTrue(refused.cause.contains(EXPLICIT_DENY), refused.cause);
        assertTrue(refused.cause.contains(OBJECT), refused.cause);
    }

    @Test
    void aDenyOnTheBucketTagKeyRefusesABucketCallOnlyWhileAbacIsEnabled() {
        S3Service s3 = bucketTagged("prod");
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(allow("s3:ListBucket"), condition("Deny", "s3:ListBucket", "s3:BucketTag/env", "prod")),
                new S3StoredResourceArns(s3));

        authorize(authorizer, "s3:ListBucket", BUCKET);
        s3.putBucketAbac("orders", "Enabled");
        AslExecutor.FailStateException refused = refused(authorizer, "s3:ListBucket", BUCKET);
        s3.putBucketAbac("orders", "Disabled");
        authorize(authorizer, "s3:ListBucket", BUCKET);

        assertTrue(refused.cause.contains(EXPLICIT_DENY), refused.cause);
    }

    @Test
    void aDenyOnTheResourceTagOfABucketRefusesABucketCallOnlyWhileAbacIsEnabled() {
        S3Service s3 = bucketTagged("prod");
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(allow("s3:ListBucket"), condition("Deny", "s3:ListBucket", "aws:ResourceTag/env", "prod")),
                new S3StoredResourceArns(s3));

        authorize(authorizer, "s3:ListBucket", BUCKET);
        s3.putBucketAbac("orders", "Enabled");
        AslExecutor.FailStateException refused = refused(authorizer, "s3:ListBucket", BUCKET);

        assertTrue(refused.cause.contains(EXPLICIT_DENY), refused.cause);
    }

    @Test
    void aTagThatDoesNotMatchTheDenyLeavesAnS3TaskAllowedWithAbacEnabled() {
        S3Service s3 = bucketTagged("dev");
        s3.putBucketAbac("orders", "Enabled");
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(allow("s3:PutObject"), condition("Deny", "s3:PutObject", "aws:ResourceTag/env", "prod")),
                new S3StoredResourceArns(s3));

        authorize(authorizer, "s3:PutObject", OBJECT);
    }

    @Test
    void anAllowOnABucketTagAllowsAnS3TaskWhereAbacIsEnabledAndTheTagMatches() {
        S3Service s3 = bucketTagged("dev");
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(condition("Allow", "s3:PutObject", "aws:ResourceTag/env", "dev")),
                new S3StoredResourceArns(s3));

        AslExecutor.FailStateException abacOff = refused(authorizer, "s3:PutObject", OBJECT);
        s3.putBucketAbac("orders", "Enabled");
        authorize(authorizer, "s3:PutObject", OBJECT);

        assertTrue(abacOff.cause.contains(NO_ALLOW + "s3:PutObject"), abacOff.cause);
    }

    @Test
    void anAllowOnABucketTagRefusesAnS3TaskWhoseBucketCarriesAnotherValue() {
        S3Service s3 = bucketTagged("prod");
        s3.putBucketAbac("orders", "Enabled");
        LambdaTaskAuthorizer authorizer = authorizer(
                List.of(condition("Allow", "s3:PutObject", "aws:ResourceTag/env", "dev")),
                new S3StoredResourceArns(s3));

        AslExecutor.FailStateException refused = refused(authorizer, "s3:PutObject", OBJECT);

        assertTrue(refused.cause.contains(NO_ALLOW + "s3:PutObject"), refused.cause);
    }

    private S3Service bucketTagged(String env) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().services().s3().mode()).thenReturn(Optional.of("memory"));
        S3Service s3 = new S3Service(new InMemoryStorageFactory("000000000000"), config, null, null, null, null, null,
                new RegionResolver(REGION, "000000000000"), JacksonConfig.jsonMapper(), null);
        s3.createBucket("orders", REGION);
        s3.putBucketTagging("orders", Map.of("env", env));
        return s3;
    }

    /** A task authorizer over the role {@code policies} give and the resources {@code stores} hold. */
    @SuppressWarnings("unchecked")
    private static LambdaTaskAuthorizer authorizer(List<String> policies, StoredResourceArns... stores) {
        IamService iamService = mock(IamService.class);
        IamRole role = new IamRole();
        role.setArn(ROLE);
        role.setRoleId("AROAEXAMPLESFNEXEC");
        role.setAssumeRolePolicyDocument(STATES_TRUST);
        when(iamService.findRole(ACCOUNT, "sfn-exec")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(policies));
        when(iamService.effectiveScpLevels(anyString())).thenReturn(null);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.<ResourcePolicyProvider>of().iterator());
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iamService, evaluator, providers,
                new ResourceArnBuilder(), resolverReading(stores), new PassedRoleLookups(iamService, List.of()));
        return new LambdaTaskAuthorizer(iamService, evaluator,
                new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(), evaluator), providers, access);
    }

    /** The resolver a direct request's check reads the keys of its resource with, over {@code stores} alone. */
    @SuppressWarnings("unchecked")
    private static IamConditionContextResolver resolverReading(StoredResourceArns... stores) {
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion(REGION);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultRegion()).thenReturn(REGION);
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(call -> List.of(stores).iterator());
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        when(spellings.iterator()).thenAnswer(call -> List.<RequestConditionSpelling>of().iterator());
        return new IamConditionContextResolver(null, null, null, null, null, spellings, stored, null, requestContext,
                new RegionResolver(REGION, ACCOUNT), config, null, mock(ResolvedServiceCatalog.class));
    }

    /** What {@code namespace}'s service holds: {@code tags} on {@code resource}, and no other resource. */
    private static StoredResourceArns tagged(String namespace, String resource, Map<String, String> tags) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return namespace;
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return resource.equals(arn) ? tags : Map.of();
            }
        };
    }

    private static void authorize(LambdaTaskAuthorizer authorizer, String action, String resource) {
        authorizer.authorize(machine(), null, DENIED, List.of(new Permission(action, resource)));
    }

    private static AslExecutor.FailStateException refused(LambdaTaskAuthorizer authorizer, String action,
                                                          String resource) {
        return assertThrows(AslExecutor.FailStateException.class, () -> authorize(authorizer, action, resource));
    }

    private static StateMachine machine() {
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn(STATE_MACHINE);
        machine.setRoleArn(ROLE);
        return machine;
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
