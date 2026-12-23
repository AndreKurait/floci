package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A layer version's policy is what lets another account read it: "To use a layer in another account, the owner of
 * that account must grant your account permission in a resource-based policy" (Lambda Developer Guide, adding layers).
 * A caller in another account whose own policy allows {@code lambda:GetLayerVersion} is refused it on the owner's
 * version until the owner grants that account, after which it is returned. The grant is only half of it: the caller's
 * own policies must allow the action as well, and a grant to one account opens nothing to another.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaLayerVersionPolicyIamIntegrationTest {

    private static final String OWNER = "741681410004";
    private static final String READER = "100000000012";
    private static final String NAMED = "100000000013";
    private static final Region REGION = Region.US_EAST_1;
    private static final String READ_LAYERS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:GetLayerVersion",
            "Resource":"*"}]}""";
    private static final String USE_LAYERS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["lambda:CreateFunction",
            "lambda:UpdateFunctionConfiguration","iam:PassRole","lambda:GetLayerVersion"],"Resource":"*"}]}""";
    private static final String CREATE_WITHOUT_LAYERS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["lambda:CreateFunction",
            "lambda:UpdateFunctionConfiguration","iam:PassRole"],"Resource":"*"}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anotherAccountReadsALayerVersionOnlyOnceItsOwnerGrantsIt() throws Exception {
        String name = "shared-layer-" + UUID.randomUUID().toString().substring(0, 8);
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), OWNER, Region.US_EAST_1, endpoint)) {
            PublishLayerVersionResponse layer = publishLayerVersion(owner, name, OWNER, Region.US_EAST_1, endpoint,
                    cleanup);
            try (LambdaClient other = userClient(READER, "read-layers", READ_LAYERS)) {
                LambdaException refused = assertThrows(LambdaException.class,
                        () -> other.getLayerVersionByArn(r -> r.arn(layer.layerVersionArn())));
                assertEquals(403, refused.statusCode());
                assertTrue(refused.awsErrorDetails().errorMessage().contains("lambda:GetLayerVersion"),
                        refused.awsErrorDetails().errorMessage());

                owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version())
                        .statementId("reader").action("lambda:GetLayerVersion").principal(READER));

                assertEquals(layer.layerVersionArn(),
                        other.getLayerVersionByArn(r -> r.arn(layer.layerVersionArn())).layerVersionArn());
                assertEquals(layer.layerVersionArn(), other.getLayerVersion(r -> r.layerName(layer.layerArn())
                        .versionNumber(layer.version())).layerVersionArn());
            }
        }
    }

    @Test
    void aGrantToAnAccountDoesNotOpenTheLayerVersionToACallerWhoseOwnPoliciesDoNotAllowIt() throws Exception {
        String name = "granted-layer-" + suffix();
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), OWNER, REGION, endpoint)) {
            PublishLayerVersionResponse layer = publishLayerVersion(owner, name, OWNER, REGION, endpoint, cleanup);
            owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version())
                    .statementId("reader").action("lambda:GetLayerVersion").principal(READER));
            try (LambdaClient other = userClient(READER, "lists-layers", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:ListLayers",
                    "Resource":"*"}]}""")) {
                LambdaException refused = assertThrows(LambdaException.class,
                        () -> other.getLayerVersionByArn(r -> r.arn(layer.layerVersionArn())));
                assertEquals(403, refused.statusCode());
            }
        }
    }

    @Test
    void aGrantToOneAccountDoesNotOpenTheLayerVersionToAnotherWhateverItsOwnPoliciesAllow() throws Exception {
        String name = "named-layer-" + suffix();
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), OWNER, REGION, endpoint)) {
            PublishLayerVersionResponse layer = publishLayerVersion(owner, name, OWNER, REGION, endpoint, cleanup);
            owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version())
                    .statementId("named").action("lambda:GetLayerVersion").principal(NAMED));
            try (LambdaClient other = userClient(READER, "all-layers", USE_LAYERS)) {
                LambdaException read = assertThrows(LambdaException.class,
                        () -> other.getLayerVersionByArn(r -> r.arn(layer.layerVersionArn())));
                assertEquals(403, read.statusCode());
                String function = "refused-" + suffix();
                LambdaException create = assertThrows(LambdaException.class,
                        () -> createFunction(other, function, layer.layerVersionArn()));
                assertEquals(403, create.statusCode());
            }
        }
    }

    @Test
    void aFunctionOfAnotherAccountUsesAGrantedLayerVersionWhenItsCallerMayGetIt() throws Exception {
        String name = "used-layer-" + suffix();
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), OWNER, REGION, endpoint)) {
            PublishLayerVersionResponse layer = publishLayerVersion(owner, name, OWNER, REGION, endpoint, cleanup);
            String arn = layer.layerVersionArn();
            String plain = "plain-" + suffix();
            String layered = "layered-" + suffix();
            String refused = "refused-" + suffix();
            try (LambdaClient allowed = userClient(READER, "use-layers", USE_LAYERS);
                 LambdaClient withoutGet = userClient(READER, "no-get-layer", CREATE_WITHOUT_LAYERS)) {
                createFunction(allowed, plain, null);
                assertEquals(403, assertThrows(LambdaException.class,
                        () -> createFunction(allowed, refused, arn)).statusCode());
                assertEquals(403, assertThrows(LambdaException.class,
                        () -> allowed.updateFunctionConfiguration(r -> r.functionName(plain).layers(arn)))
                        .statusCode());

                owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version())
                        .statementId("reader").action("lambda:GetLayerVersion").principal(READER));

                createFunction(allowed, layered, arn);
                assertEquals(arn, allowed.updateFunctionConfiguration(r -> r.functionName(plain).layers(arn))
                        .layers().getFirst().arn());
                assertEquals(403, assertThrows(LambdaException.class,
                        () -> createFunction(withoutGet, refused, arn)).statusCode());
                assertEquals(403, assertThrows(LambdaException.class, () -> withoutGet
                        .updateFunctionConfiguration(r -> r.functionName(layered).layers(arn))).statusCode());
            }
        }
    }

    private LambdaClient userClient(String account, String policyName, String policy) {
        String user = "layer-user-" + suffix();
        String authorization = auth(account, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, policyName, policy);
        return AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(), credentials.secretAccessKey(),
                REGION, endpoint);
    }

    private void createFunction(LambdaClient caller, String name, String layer) {
        String role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), READER);
        caller.createFunction(r -> {
            r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                            "exports.handler = async () => 'ok';"))));
            if (layer != null) {
                r.layers(layer);
            }
        });
        cleanup.register(() -> {
            try (LambdaClient root = AwsTestClients.create(LambdaClient.builder(), READER, REGION, endpoint)) {
                root.deleteFunction(r -> r.functionName(name));
            }
        });
    }
}
