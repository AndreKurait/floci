package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testing.ZipFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingActivity;
import software.amazon.awssdk.services.applicationautoscaling.model.ScheduledAction;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetFunctionResponse;
import software.amazon.awssdk.services.lambda.model.GetProvisionedConcurrencyConfigResponse;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.applicationautoscaling.ScheduledActionFixtures.schedule;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Public SDK calls drive the real background scheduler and Docker Lambda pool. */
@QuarkusTest
@Timeout(420)
class LambdaScheduledActionSdkTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DIMENSION = "lambda:function:ProvisionedConcurrency";
    private static final String FUNCTION = "scheduled";
    private static final String CODE = """
            import os
            def handler(event, context):
                return {'initialization': os.environ.get('AWS_LAMBDA_INITIALIZATION_TYPE'),
                        'version': context.function_version}
            """;

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount otherAccount = new TestAccount();
    private final List<Scope> scopes = new ArrayList<>();

    /** The containers of a function go with it. */
    @AfterEach
    void deleteFunctions() {
        scopes.forEach(scope -> scope.lambda.deleteFunction(b -> b.functionName(FUNCTION)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scheduledBoundsInitializeAndRemoveAliasOrVersionCapacity(boolean alias) {
        Scope scope = scope(account, Region.US_EAST_1, alias);
        scope.register(false);
        ScalableTarget target = scope.target();
        ScheduledAction original = scope.put("out", 1, null);
        scope.awaitActivity("out");
        scope.assertReady();
        scope.invoke();
        scope.assertBounds(1, 1);
        scope.assertActionIdentity(original);

        scope.put("minimum", 0, null);
        scope.awaitActivity("minimum");
        scope.assertBounds(0, 1);
        scope.assertReady();
        scope.put("in", null, 0);
        scope.awaitActivity("in");
        await().atMost(Duration.ofSeconds(90)).untilAsserted(scope::assertCapacityAbsent);
        scope.assertBounds(0, 0);
        assertEquals(target.scalableTargetARN(), scope.target().scalableTargetARN());
        assertEquals(target.creationTime(), scope.target().creationTime());
        scope.assertFunctionUnchanged();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void suspendedOccurrenceRequiresExplicitReschedule(boolean alias) {
        Scope scope = scope(account, Region.US_EAST_1, alias);
        scope.register(true);
        ScheduledAction original = scope.put("suspended", 1, 1);
        scope.waitPastDeadline();
        assertTrue(scope.activities().isEmpty());
        scope.assertBounds(0, 1);
        scope.assertCapacityAbsent();
        scope.scaling.registerScalableTarget(b -> b.serviceNamespace("lambda").resourceId(scope.resource)
                .scalableDimension(DIMENSION).suspendedState(s -> s.scheduledScalingSuspended(false)
                        .dynamicScalingInSuspended(true).dynamicScalingOutSuspended(true)));
        scope.assertCapacityAbsent();
        scope.deadline = Instant.now().plusSeconds(3);
        scope.scaling.putScheduledAction(b -> b.serviceNamespace("lambda").resourceId(scope.resource)
                .scalableDimension(DIMENSION).scheduledActionName("suspended").schedule(schedule(scope.deadline)));
        scope.awaitActivity("suspended");
        scope.assertReady();
        scope.assertBounds(1, 1);
        scope.assertActionIdentity(original);
        scope.invoke();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationAndDeregistrationPreserveNativeCapacity(boolean alias) {
        Scope scope = scope(account, Region.US_EAST_1, alias);
        scope.lambda.putProvisionedConcurrencyConfig(b -> b.functionName(FUNCTION)
                .qualifier(scope.qualifier).provisionedConcurrentExecutions(1));
        scope.assertReady();
        scope.register(false);
        scope.put("cancel", 0, 0);
        scope.scaling.deleteScheduledAction(b -> b.serviceNamespace("lambda").resourceId(scope.resource)
                .scalableDimension(DIMENSION).scheduledActionName("cancel"));
        scope.waitPastDeadline();
        assertTrue(scope.actions().isEmpty());
        assertTrue(scope.activities().isEmpty());
        scope.assertReady();
        scope.put("deregister", 0, 0);
        scope.scaling.deregisterScalableTarget(b -> b.serviceNamespace("lambda").resourceId(scope.resource)
                .scalableDimension(DIMENSION));
        assertTrue(scope.actions().isEmpty());
        scope.waitPastDeadline();
        assertTrue(scope.targets().isEmpty());
        assertTrue(scope.actions().isEmpty());
        scope.assertReady();
        scope.invoke();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void backgroundSchedulingUsesTheTargetAccountAndRegion(boolean alias) {
        Scope owner = scope(account, Region.US_EAST_1, alias);
        List<Scope> others = List.of(scope(otherAccount, Region.US_EAST_1, alias),
                scope(account, Region.US_WEST_2, alias));
        for (Scope scope : scopes) {
            scope.register(false);
            scope.assertCapacityAbsent();
            assertEquals(owner.resource, scope.resource);
        }
        owner.put("owner-only", 1, 1);
        owner.awaitActivity("owner-only");
        owner.assertReady();
        owner.invoke();
        for (Scope other : others) {
            assertTrue(other.actions().isEmpty());
            assertTrue(other.activities().isEmpty());
            other.assertBounds(0, 1);
            other.assertCapacityAbsent();
            other.assertFunctionUnchanged();
        }
    }

    private Scope scope(TestAccount owner, Region region, boolean alias) {
        Scope scope = new Scope(owner, region, alias);
        scopes.add(scope);
        return scope;
    }

    /** The function with a version, and an alias of it if wanted, in one Region of an account. */
    private static final class Scope {
        private final ApplicationAutoScalingClient scaling;
        private final LambdaClient lambda;
        private final String scopeOfArns;
        private final String version;
        private final String qualifier;
        private final String resource;
        private final List<Object> function;
        private Instant deadline;

        private Scope(TestAccount owner, Region region, boolean alias) {
            scaling = owner.client(ApplicationAutoScalingClient.builder(), region);
            lambda = owner.client(LambdaClient.builder(), region);
            scopeOfArns = ":" + region.id() + ":" + owner.id() + ":";
            String role = owner.client(IamClient.builder(), region).createRole(b -> b
                    .roleName(FUNCTION + "-" + region.id())
                    .assumeRolePolicyDocument(IamTestPolicies.LAMBDA_TRUST_POLICY)).role().arn();
            lambda.createFunction(b -> b.functionName(FUNCTION).runtime("python3.12").handler("index.handler")
                    .role(role).memorySize(128).timeout(10).tags(Map.of("fixture", "scheduled"))
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(ZipFixtures.zipOf("index.py", CODE)))));
            version = lambda.publishVersion(b -> b.functionName(FUNCTION)).version();
            qualifier = alias ? "live" : version;
            resource = "function:" + FUNCTION + ":" + qualifier;
            if (alias) {
                lambda.createAlias(b -> b.functionName(FUNCTION).name(qualifier).functionVersion(version));
            }
            function = function();
        }

        /** What says which function, role and version it is. */
        private List<Object> function() {
            GetFunctionResponse latest = lambda.getFunction(b -> b.functionName(FUNCTION));
            return List.of(latest.configuration().functionArn(), latest.configuration().role(), latest.tags(),
                    lambda.getFunction(b -> b.functionName(FUNCTION).qualifier(qualifier)).configuration().version());
        }

        private void assertFunctionUnchanged() {
            assertEquals(function, function());
        }

        private void register(boolean suspended) {
            scaling.registerScalableTarget(b -> b.serviceNamespace("lambda").resourceId(resource)
                    .scalableDimension(DIMENSION).minCapacity(0).maxCapacity(1)
                    .tags(Map.of("fixture", "target")).suspendedState(s -> s.scheduledScalingSuspended(suspended)));
            assertEquals("target", scaling.listTagsForResource(b -> b.resourceARN(target().scalableTargetARN()))
                    .tags().get("fixture"));
        }

        private List<ScalableTarget> targets() {
            return scaling.describeScalableTargets(b -> b.serviceNamespace("lambda")
                    .resourceIds(resource).scalableDimension(DIMENSION)).scalableTargets();
        }

        private ScalableTarget target() {
            List<ScalableTarget> targets = targets();
            assertEquals(1, targets.size());
            ScalableTarget target = targets.getFirst();
            assertEquals(resource, target.resourceId());
            assertEquals(DIMENSION, target.scalableDimensionAsString());
            assertEquals("lambda", target.serviceNamespaceAsString());
            assertTrue(target.scalableTargetARN().contains(scopeOfArns));
            return target;
        }

        private void assertBounds(int min, int max) {
            assertEquals(min, target().minCapacity());
            assertEquals(max, target().maxCapacity());
        }

        private ScheduledAction put(String name, Integer min, Integer max) {
            deadline = Instant.now().plusSeconds(3);
            scaling.putScheduledAction(b -> b.serviceNamespace("lambda").resourceId(resource)
                    .scalableDimension(DIMENSION).scheduledActionName(name).schedule(schedule(deadline)).timezone("UTC")
                    .scalableTargetAction(a -> a.minCapacity(min).maxCapacity(max)));
            ScheduledAction action = action(name);
            assertEquals(schedule(deadline), action.schedule());
            assertEquals(min, action.scalableTargetAction().minCapacity());
            assertEquals(max, action.scalableTargetAction().maxCapacity());
            assertEquals(resource, action.resourceId());
            assertEquals(DIMENSION, action.scalableDimensionAsString());
            assertNotNull(action.creationTime());
            assertTrue(action.scheduledActionARN().contains(scopeOfArns));
            return action;
        }

        private List<ScheduledAction> actions() {
            return scaling.describeScheduledActions(b -> b.serviceNamespace("lambda").resourceId(resource)
                    .scalableDimension(DIMENSION)).scheduledActions();
        }

        private ScheduledAction action(String name) {
            return actions().stream().filter(a -> name.equals(a.scheduledActionName())).findFirst().orElseThrow();
        }

        private void assertActionIdentity(ScheduledAction original) {
            ScheduledAction current = action(original.scheduledActionName());
            assertEquals(original.scheduledActionARN(), current.scheduledActionARN());
            assertEquals(original.creationTime(), current.creationTime());
            assertEquals(original.resourceId(), current.resourceId());
            assertEquals("UTC", current.timezone());
        }

        private List<ScalingActivity> activities() {
            return scaling.describeScalingActivities(b -> b.serviceNamespace("lambda").resourceId(resource)
                    .scalableDimension(DIMENSION)).scalingActivities();
        }

        private void awaitActivity(String name) {
            List<ScalingActivity> matching = await().atMost(Duration.ofSeconds(40)).until(() -> activities().stream()
                    .filter(a -> ("scheduled action " + name).equals(a.cause())).toList(), found -> !found.isEmpty());
            assertEquals(1, matching.size());
            ScalingActivity activity = matching.getFirst();
            assertEquals("Successful", activity.statusCodeAsString(), activity.toString());
            assertEquals(resource, activity.resourceId());
            assertEquals(DIMENSION, activity.scalableDimensionAsString());
            assertNotNull(activity.startTime());
            assertNotNull(activity.endTime());
        }

        private GetProvisionedConcurrencyConfigResponse capacity() {
            return lambda.getProvisionedConcurrencyConfig(b -> b.functionName(FUNCTION).qualifier(qualifier));
        }

        private void assertReady() {
            GetProvisionedConcurrencyConfigResponse ready = await().atMost(Duration.ofSeconds(90)).until(() -> {
                GetProvisionedConcurrencyConfigResponse current = capacity();
                assertEquals(1, current.requestedProvisionedConcurrentExecutions());
                assertNotEquals("FAILED", current.statusAsString(), current.toString());
                return current;
            }, current -> "READY".equals(current.statusAsString()));
            assertEquals(1, ready.allocatedProvisionedConcurrentExecutions());
        }

        private void assertCapacityAbsent() {
            AwsSdkErrors.assertAwsError("ProvisionedConcurrencyConfigNotFoundException", 404, this::capacity);
        }

        private void invoke() {
            InvokeResponse response = lambda.invoke(b -> b.functionName(FUNCTION).qualifier(qualifier)
                    .payload(SdkBytes.fromUtf8String("{}")));
            assertEquals(200, response.statusCode());
            assertNull(response.functionError());
            assertEquals(version, response.executedVersion());
            JsonNode value = MAPPER.readTree(response.payload().asByteArray());
            assertEquals("provisioned-concurrency", value.path("initialization").asString());
            assertEquals(version, value.path("version").asString());
        }

        private void waitPastDeadline() {
            await().atMost(Duration.ofSeconds(15)).until(() -> Instant.now().isAfter(deadline.plusSeconds(2)));
        }
    }
}
