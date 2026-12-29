package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.AliasRoutingConfiguration;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.lambda.model.GetAliasResponse;

import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Published versions remain protected while either target of a weighted alias references them. */
@QuarkusTest
@Timeout(90)
class LambdaWeightedAliasVersionDeletionSdkTest {
    private static final String FUNCTION = "weighted-version";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final LambdaClient lambda = account.client(LambdaClient.builder());
    private String primaryVersion;
    private String secondaryVersion;
    private GetAliasResponse before;
    private FunctionConfiguration primary;
    private FunctionConfiguration secondary;
    private FunctionConfiguration latest;

    @BeforeEach
    void createWeightedAlias() {
        String role = account.client(IamClient.builder()).createRole(request -> request.roleName(FUNCTION)
                .assumeRolePolicyDocument(IamTestPolicies.LAMBDA_TRUST_POLICY)).role().arn();
        LambdaFunctionFixtures.createNodeJsFunction(lambda, FUNCTION, role, "exports.handler = async () => 1;");
        primaryVersion = publish();
        lambda.updateFunctionCode(request -> request.functionName(FUNCTION).zipFile(SdkBytes.fromByteArray(
                LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 2;"))));
        secondaryVersion = publish();
        lambda.createAlias(request -> request.functionName(FUNCTION).name("live").description("owned weighted alias")
                .functionVersion(primaryVersion)
                .routingConfig(config -> config.additionalVersionWeights(Map.of(secondaryVersion, 0.1))));
        before = alias();
        primary = configuration(primaryVersion);
        secondary = configuration(secondaryVersion);
        latest = configuration("$LATEST");
        assertEquals(Map.of(secondaryVersion, 0.1), before.routingConfig().additionalVersionWeights());
    }

    @Test
    void weightedReferenceRefusesDeletionAndRemovingItAllowsAnUnchangedRetry() {
        assertNotEquals(primary.version(), secondary.version());
        assertNotEquals(primary.codeSha256(), secondary.codeSha256());
        assertEquals(primary.role(), secondary.role());
        assertEquals(primary.deadLetterConfig(), secondary.deadLetterConfig());
        assertEquals(primary.version(), before.functionVersion());

        assertInUse(secondaryVersion);
        assertUnchanged(before);

        deleteAlias();
        lambda.createAlias(request -> request.functionName(FUNCTION).name("live")
                .description(before.description()).functionVersion(primaryVersion));
        GetAliasResponse cleared = assertCleared(before.description());
        assertSecondaryGoesAlone(cleared);

        deleteAlias();
        deleteVersion(primaryVersion);
        assertEquals(latest, configuration("$LATEST"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void omittedRoutingKeepsWeightsWhileExplicitEmptyWeightsClearThemAndUnblockDeletion(boolean includeWeights) {
        lambda.updateAlias(request -> request.functionName(FUNCTION).name("live")
                .description("updated without routing"));
        GetAliasResponse omitted = alias();
        assertEquals(before.functionVersion(), omitted.functionVersion());
        assertEquals(before.aliasArn(), omitted.aliasArn());
        assertEquals(before.routingConfig(), omitted.routingConfig());
        assertEquals("updated without routing", omitted.description());
        assertUnchanged(omitted);

        AliasRoutingConfiguration.Builder routing = AliasRoutingConfiguration.builder();
        if (includeWeights) {
            routing.additionalVersionWeights(Map.of());
        }
        lambda.updateAlias(request -> request.functionName(FUNCTION).name("live")
                .functionVersion(primaryVersion).routingConfig(routing.build()));
        GetAliasResponse cleared = assertCleared(omitted.description());
        assertUnchanged(cleared);
        assertSecondaryGoesAlone(cleared);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"invalid\"", "42", "true", "[]"})
    void malformedWeightTypesAreRejectedBeforeChangingAnyAliasOrVersion(String malformedWeights) {
        LambdaRestFixtures.lambda(account.id())
                .body("{\"Description\":\"must not persist\",\"RoutingConfig\":{\"AdditionalVersionWeights\":"
                        + malformedWeights + "}}")
                .when().put("/2015-03-31/functions/" + FUNCTION + "/aliases/live")
                .then().statusCode(400).body("__type", equalTo("InvalidParameterValueException"));
        assertUnchanged(before);
    }

    private String publish() {
        await().until(() -> configuration("$LATEST"), current -> "Active".equals(current.stateAsString())
                && !"InProgress".equals(current.lastUpdateStatusAsString()));
        return lambda.publishVersion(request -> request.functionName(FUNCTION)).version();
    }

    private FunctionConfiguration configuration(String version) {
        return lambda.getFunction(request -> request.functionName(FUNCTION).qualifier(version)).configuration();
    }

    private GetAliasResponse alias() {
        return lambda.getAlias(request -> request.functionName(FUNCTION).name("live"));
    }

    private void deleteAlias() {
        lambda.deleteAlias(request -> request.functionName(FUNCTION).name("live"));
        AwsSdkErrors.assertAwsError("ResourceNotFoundException", 404, this::alias);
    }

    private void deleteVersion(String version) {
        lambda.deleteFunction(request -> request.functionName(FUNCTION).qualifier(version));
        AwsSdkErrors.assertAwsError("ResourceNotFoundException", 404, () -> configuration(version));
    }

    private void assertInUse(String version) {
        AwsSdkErrors.assertAwsError("ResourceConflictException", 409,
                () -> lambda.deleteFunction(request -> request.functionName(FUNCTION).qualifier(version)));
    }

    private void assertUnchanged(GetAliasResponse expected) {
        assertTrue(expected.equalsBySdkFields(alias()));
        assertEquals(primary, configuration(primaryVersion));
        assertEquals(secondary, configuration(secondaryVersion));
        assertEquals(latest, configuration("$LATEST"));
    }

    /** The alias as it is now: at the primary version alone. */
    private GetAliasResponse assertCleared(String description) {
        GetAliasResponse cleared = alias();
        assertEquals(primaryVersion, cleared.functionVersion());
        assertEquals(before.aliasArn(), cleared.aliasArn());
        assertEquals(description, cleared.description());
        assertTrue(cleared.routingConfig() == null
                || cleared.routingConfig().additionalVersionWeights().isEmpty());
        return cleared;
    }

    /** The version without a reference can be deleted, the one the alias points to can't. */
    private void assertSecondaryGoesAlone(GetAliasResponse cleared) {
        deleteVersion(secondaryVersion);
        assertInUse(primaryVersion);
        assertTrue(cleared.equalsBySdkFields(alias()));
        assertEquals(primary, configuration(primaryVersion));
        assertEquals(latest, configuration("$LATEST"));
    }
}
