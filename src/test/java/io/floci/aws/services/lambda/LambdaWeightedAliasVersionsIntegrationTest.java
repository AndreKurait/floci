package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codedeploy.model.ComputePlatform;
import software.amazon.awssdk.services.codedeploy.model.DeploymentInfo;
import software.amazon.awssdk.services.codedeploy.model.DeploymentStatus;
import software.amazon.awssdk.services.codedeploy.model.LifecycleEvent;
import software.amazon.awssdk.services.codedeploy.model.LifecycleEventStatus;
import software.amazon.awssdk.services.codedeploy.model.RevisionLocationType;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.AliasRoutingConfiguration;
import software.amazon.awssdk.services.lambda.model.DeadLetterConfig;
import software.amazon.awssdk.services.lambda.model.GetAliasResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The versions a weighted alias may join: published ones with the same execution role and the same dead-letter queue,
 * or none. CreateAlias and UpdateAlias refuse any other pair, and a refused call leaves nothing behind.
 */
@QuarkusTest
class LambdaWeightedAliasVersionsIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/weighted-alias-role";
    private static final String OTHER_ROLE = "arn:aws:iam::000000000000:role/weighted-alias-other-role";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:weighted-alias-dlq";
    private static final String OTHER_QUEUE = "arn:aws:sqs:us-east-1:000000000000:weighted-alias-other-dlq";
    private static final String SAME_ROLE = "Specified versions must be associated with the same execution role";
    private static final String SAME_QUEUE = "Specified versions must be configured with the same DLQ target";
    private static final String NOT_LATEST = "$LATEST is not supported for an alias pointing to more than 1 version";

    private final String fn = "weighted-alias-" + Long.toString(System.nanoTime(), 36);
    private LambdaClient lambda;

    @BeforeEach
    void setUp() {
        lambda = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1);
        String code = LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => 1;\n");
        lambda.createFunction(r -> r.functionName(fn).runtime(Runtime.NODEJS22_X).role(ROLE).handler("index.handler")
                .code(c -> c.zipFile(SdkBytes.fromByteArray(Base64.getDecoder().decode(code)))));
    }

    @AfterEach
    void cleanUp() {
        try {
            lambda.deleteFunction(r -> r.functionName(fn));
        } finally {
            lambda.close();
        }
    }

    @Test
    void versionsOfTwoExecutionRolesAreNotJoined() {
        String first = publish(ROLE, null);
        String second = publish(ROLE, null);
        String other = publish(OTHER_ROLE, null);

        assertNotJoined(first, second, other, SAME_ROLE);
    }

    @Test
    void versionsOfTwoDeadLetterQueuesAreNotJoined() {
        String first = publish(ROLE, QUEUE);
        String second = publish(ROLE, QUEUE);
        String other = publish(ROLE, OTHER_QUEUE);

        assertNotJoined(first, second, other, SAME_QUEUE);
    }

    @Test
    void aVersionWithoutADeadLetterQueueIsNotJoinedWithOneThatHasIt() {
        String first = publish(ROLE, QUEUE);
        String second = publish(ROLE, QUEUE);
        String none = publish(ROLE, "");

        assertNotJoined(first, second, none, SAME_QUEUE);
    }

    @Test
    void aClearedDeadLetterQueueIsNoQueue() {
        String never = publish(ROLE, null);
        publish(ROLE, QUEUE);
        String cleared = publish(ROLE, "");

        create("live", never, weigh(cleared));

        assertRoutes("live", never, Map.of(cleared, 0.5));
    }

    @Test
    void theUnpublishedVersionIsNotJoined() {
        String version = publish(ROLE, null);
        assertRefused(NOT_LATEST, () -> create("split", "$LATEST", weigh(version)));
        assertNoAlias("split");
        create("head", "$LATEST", null);

        assertRefused(NOT_LATEST, () -> update("head", null, weigh(version)));

        assertRoutes("head", "$LATEST", null);
        AwsSdkErrors.assertAwsError("ValidationException", 400, "1 validation error detected: Value '{$LATEST=0.5}' at"
                + " 'routingConfig.additionalVersionWeights' failed to satisfy constraint: Map keys must satisfy"
                + " constraint: [Member must have length less than or equal to 1024, Member must have length"
                + " greater than or equal to 1, Member must satisfy regular expression pattern: [0-9]+]",
                () -> create("split", version, weigh("$LATEST")));
        assertNoAlias("split");
    }

    @Test
    void aVersionThatDoesNotExistIsNotJoined() {
        String version = publish(ROLE, null);

        AwsSdkErrors.assertAwsError("ResourceNotFoundException", 404,
                "Function not found: arn:aws:lambda:us-east-1:000000000000:function:" + fn + ":593",
                () -> create("missing", version, weigh("593")));

        assertNoAlias("missing");
    }

    /** CodeDeploy shifts the alias by UpdateAlias, so its first step is the pair that is refused. */
    @Test
    void aCanaryDeploymentBetweenVersionsOfTwoExecutionRolesFailsAndTheAliasStays() {
        String first = publish(ROLE, null);
        String other = publish(OTHER_ROLE, null);
        create("live", first, null);
        String appSpec = """
                {"version": "0.0", "Resources": [{"fn": {"Type": "AWS::Lambda::Function", "Properties": {
                  "Name": "%s", "Alias": "live", "CurrentVersion": "%s", "TargetVersion": "%s"}}}]}
                """.formatted(fn, first, other);
        try (CodeDeployClient codeDeploy = AwsTestClients.create(CodeDeployClient.builder(), "test",
                Region.US_EAST_1)) {
            codeDeploy.createApplication(r -> r.applicationName(fn).computePlatform(ComputePlatform.LAMBDA));
            try {
                codeDeploy.createDeploymentGroup(r -> r.applicationName(fn).deploymentGroupName("canary")
                        .serviceRoleArn(ROLE).deploymentConfigName("CodeDeployDefault.LambdaCanary10Percent5Minutes"));
                String id = codeDeploy.createDeployment(r -> r.applicationName(fn).deploymentGroupName("canary")
                        .revision(revision -> revision.revisionType(RevisionLocationType.APP_SPEC_CONTENT)
                                .appSpecContent(spec -> spec.content(appSpec)))).deploymentId();
                DeploymentInfo ended = await().atMost(Duration.ofSeconds(20)).until(
                        () -> codeDeploy.getDeployment(r -> r.deploymentId(id)).deploymentInfo(),
                        info -> info.errorInformation() != null || info.status() == DeploymentStatus.SUCCEEDED);
                assertEquals(DeploymentStatus.FAILED, ended.status());
                assertEquals(SAME_ROLE, ended.errorInformation().message());
                LifecycleEvent shift = codeDeploy.batchGetDeploymentTargets(
                                r -> r.deploymentId(id).targetIds(fn + ":live")).deploymentTargets()
                        .getFirst().lambdaTarget().lifecycleEvents().getLast();
                assertEquals("AllowTraffic", shift.lifecycleEventName());
                assertEquals(LifecycleEventStatus.FAILED, shift.status());
            } finally {
                codeDeploy.deleteApplication(r -> r.applicationName(fn));
            }
        }
        assertRoutes("live", first, null);
    }

    /** {@code other} is refused beside {@code first} by both calls, also when it becomes the alias's own version. */
    private void assertNotJoined(String first, String second, String other, String message) {
        assertRefused(message, () -> create("mixed", first, weigh(other)));
        assertNoAlias("mixed");
        create("live", first, null);
        assertRefused(message, () -> update("live", null, weigh(other)));
        assertRoutes("live", first, null);

        update("live", null, weigh(second));
        assertRoutes("live", first, Map.of(second, 0.5));
        assertRefused(message, () -> update("live", other, null));
        assertRoutes("live", first, Map.of(second, 0.5));

        update("live", other, Map.of());
        assertRoutes("live", other, null);
    }

    /** Publishes a version of its own with {@code role} and the queue, which a null leaves as it is. */
    private String publish(String role, String queue) {
        DeadLetterConfig deadLetters = queue == null ? null : DeadLetterConfig.builder().targetArn(queue).build();
        lambda.updateFunctionConfiguration(r -> r.functionName(fn).role(role).deadLetterConfig(deadLetters));
        return lambda.publishVersion(r -> r.functionName(fn)).version();
    }

    private static Map<String, Double> weigh(String version) {
        return Map.of(version, 0.5);
    }

    private void create(String alias, String version, Map<String, Double> weights) {
        lambda.createAlias(r -> r.functionName(fn).name(alias).functionVersion(version)
                .routingConfig(routing(weights)));
    }

    private void update(String alias, String version, Map<String, Double> weights) {
        lambda.updateAlias(r -> r.functionName(fn).name(alias).functionVersion(version)
                .routingConfig(routing(weights)));
    }

    private static AliasRoutingConfiguration routing(Map<String, Double> weights) {
        return weights == null ? null : AliasRoutingConfiguration.builder().additionalVersionWeights(weights).build();
    }

    private void assertRefused(String message, Executable call) {
        AwsSdkErrors.assertAwsError("InvalidParameterValueException", 400, message, call);
    }

    private void assertNoAlias(String alias) {
        assertThrows(ResourceNotFoundException.class, () -> lambda.getAlias(r -> r.functionName(fn).name(alias)));
    }

    private void assertRoutes(String alias, String version, Map<String, Double> weights) {
        GetAliasResponse stored = lambda.getAlias(r -> r.functionName(fn).name(alias));
        assertEquals(version, stored.functionVersion());
        AliasRoutingConfiguration routing = stored.routingConfig();
        assertEquals(weights, routing == null ? null : routing.additionalVersionWeights());
    }
}
