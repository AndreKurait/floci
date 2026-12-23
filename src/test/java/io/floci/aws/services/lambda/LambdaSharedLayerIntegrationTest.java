package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.net.URI;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "To use a layer in another account, the owner of that account must grant your account permission in a
 * resource-based policy" (Lambda Developer Guide, providing access to layers). A function of an account its layer
 * version's policy names uses the layer and GetLayerVersion returns it, while an account the policy does not name, or
 * a layer version with no policy, is refused as before. What the owner shares is read only: the account it is shared
 * with deletes nothing of the owner's and changes nothing of its policy.
 */
@QuarkusTest
class LambdaSharedLayerIntegrationTest {

    private static final String OWNER = "741681410031";
    private static final String GRANTEE = "741681410032";
    private static final String OTHER = "741681410033";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aLayerItsOwnerGrantedToAnAccountIsReadAndUsedByThatAccountOnly() throws Exception {
        String name = "shared-" + suffix();
        try (LambdaClient owner = client(OWNER); LambdaClient grantee = client(GRANTEE);
             LambdaClient other = client(OTHER)) {
            PublishLayerVersionResponse layer = publishLayerVersion(owner, name, OWNER, REGION, endpoint, cleanup);
            String arn = layer.layerVersionArn();
            assertRefused(grantee, GRANTEE, layer);

            owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version())
                    .statementId("grantee").action("lambda:GetLayerVersion").principal(GRANTEE));

            assertEquals(arn, grantee.getLayerVersionByArn(r -> r.arn(arn)).layerVersionArn());
            assertEquals(arn, grantee.getLayerVersion(r -> r.layerName(layer.layerArn())
                    .versionNumber(layer.version())).layerVersionArn());
            String used = createFunction(grantee, GRANTEE, arn);
            assertEquals(arn, grantee.getFunctionConfiguration(r -> r.functionName(used)).layers().getFirst().arn());
            String plain = createFunction(grantee, GRANTEE, null);
            assertEquals(arn, grantee.updateFunctionConfiguration(r -> r.functionName(plain).layers(arn))
                    .layers().getFirst().arn());

            assertRefused(other, OTHER, layer);
            String untouched = createFunction(other, OTHER, null);
            assertAccessDenied(assertThrows(LambdaException.class,
                    () -> other.updateFunctionConfiguration(r -> r.functionName(untouched).layers(arn))));
            assertTrue(other.getFunctionConfiguration(r -> r.functionName(untouched)).layers().isEmpty());

            owner.deleteLayerVersion(r -> r.layerName(name).versionNumber(layer.version()));
            assertRefused(grantee, GRANTEE, layer);
        }
    }

    @Test
    void aLayerWithNoPolicyOrAPolicyForAnotherAccountIsNotSharedWithTheAccount() throws Exception {
        try (LambdaClient owner = client(OWNER); LambdaClient grantee = client(GRANTEE)) {
            String bare = "bare-" + suffix();
            PublishLayerVersionResponse withoutPolicy = publishLayerVersion(owner, bare, OWNER, REGION, endpoint,
                    cleanup);
            String named = "named-" + suffix();
            PublishLayerVersionResponse forOther = publishLayerVersion(owner, named, OWNER, REGION, endpoint, cleanup);
            owner.addLayerVersionPermission(r -> r.layerName(named).versionNumber(forOther.version())
                    .statementId("other").action("lambda:GetLayerVersion").principal(OTHER));

            assertRefused(grantee, GRANTEE, withoutPolicy);
            assertRefused(grantee, GRANTEE, forOther);
        }
    }

    @Test
    void anAccountGrantedAReadCannotDeleteOrChangeTheOwnersLayerVersion() throws Exception {
        String name = "kept-" + suffix();
        try (LambdaClient owner = client(OWNER); LambdaClient grantee = client(GRANTEE)) {
            PublishLayerVersionResponse layer = publishLayerVersion(owner, name, OWNER, REGION, endpoint, cleanup);
            owner.addLayerVersionPermission(r -> r.layerName(name).versionNumber(layer.version())
                    .statementId("grantee").action("lambda:GetLayerVersion").principal(GRANTEE));

            grantee.deleteLayerVersion(r -> r.layerName(layer.layerArn()).versionNumber(layer.version()));
            assertThrows(ResourceNotFoundException.class, () -> grantee.addLayerVersionPermission(r -> r
                    .layerName(layer.layerArn()).versionNumber(layer.version()).statementId("widened")
                    .action("lambda:GetLayerVersion").principal("*")));
            assertThrows(ResourceNotFoundException.class, () -> grantee.getLayerVersionPolicy(r -> r
                    .layerName(layer.layerArn()).versionNumber(layer.version())));
            assertThrows(ResourceNotFoundException.class, () -> grantee.removeLayerVersionPermission(r -> r
                    .layerName(layer.layerArn()).versionNumber(layer.version()).statementId("grantee")));

            assertEquals(layer.layerVersionArn(), owner.getLayerVersion(r -> r.layerName(name)
                    .versionNumber(layer.version())).layerVersionArn());
            String policy = owner.getLayerVersionPolicy(r -> r.layerName(name).versionNumber(layer.version()))
                    .policy();
            assertTrue(policy.contains("grantee"), policy);
            assertFalse(policy.contains("widened"), policy);
        }
    }

    private void assertRefused(LambdaClient caller, String account, PublishLayerVersionResponse layer) {
        String arn = layer.layerVersionArn();
        assertThrows(ResourceNotFoundException.class, () -> caller.getLayerVersionByArn(r -> r.arn(arn)));
        assertThrows(ResourceNotFoundException.class, () -> caller.getLayerVersion(r -> r.layerName(layer.layerArn())
                .versionNumber(layer.version())));
        String function = "refused-" + suffix();
        assertAccessDenied(assertThrows(LambdaException.class, () -> createFunction(caller, account, function, arn)));
        assertThrows(ResourceNotFoundException.class, () -> caller.getFunction(r -> r.functionName(function)));
    }

    private static void assertAccessDenied(LambdaException e) {
        assertEquals(403, e.statusCode());
        assertEquals("AccessDeniedException", e.awsErrorDetails().errorCode());
        assertTrue(e.awsErrorDetails().errorMessage().contains("lambda:GetLayerVersion"),
                e.awsErrorDetails().errorMessage());
    }

    private String createFunction(LambdaClient caller, String account, String layer) {
        String name = "fn-" + suffix();
        createFunction(caller, account, name, layer);
        cleanup.register(() -> {
            try (LambdaClient owner = client(account)) {
                owner.deleteFunction(r -> r.functionName(name));
            }
        });
        return name;
    }

    private static void createFunction(LambdaClient caller, String account, String name, String layer) {
        caller.createFunction(r -> {
            r.functionName(name).runtime("nodejs22.x").handler("index.handler")
                    .role("arn:aws:iam::" + account + ":role/shared-layer-role")
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                            "exports.handler = async () => 'ok';"))));
            if (layer != null) {
                r.layers(layer);
            }
        });
    }

    private LambdaClient client(String account) {
        return AwsTestClients.create(LambdaClient.builder(), account, REGION, endpoint);
    }
}
