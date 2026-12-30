package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.AliasConfiguration;
import software.amazon.awssdk.services.lambda.model.GetAliasResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An alias names a version the function has, as AWS's own checks record it (aws/aws-emulator-evaluation-suite,
 * {@code wire/lambda/version-alias-routing.json},
 * {@code wire/lambda/update-alias-function-version-length-bounds.json}).
 */
@QuarkusTest
class LambdaAliasVersionIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    private LambdaClient lambda;
    private String function;
    private String arn;

    @BeforeEach
    void createFunction() {
        lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        function = "alias-version-" + UUID.randomUUID().toString().substring(0, 8);
        arn = LambdaFunctionFixtures.createNodeJsFunction(lambda, function,
                "arn:aws:iam::" + ACCOUNT + ":role/lambda-role");
        lambda.publishVersion(r -> r.functionName(function));
        lambda.createAlias(r -> r.functionName(function).name("live").functionVersion("1"));
    }

    @AfterEach
    void deleteFunction() {
        lambda.deleteFunction(r -> r.functionName(function));
        lambda.close();
    }

    @Test
    void anAliasIsOnlyGivenAVersionTheFunctionHas() {
        notFound(() -> lambda.createAlias(r -> r.functionName(function).name("next").functionVersion("2")));
        notFound(() -> lambda.updateAlias(r -> r.functionName(function).name("live").functionVersion("2")
                .description("moved")));
        assertEquals(List.of("live"), lambda.listAliases(r -> r.functionName(function)).aliases().stream()
                .map(AliasConfiguration::name).toList());
        GetAliasResponse live = lambda.getAlias(r -> r.functionName(function).name("live"));
        assertEquals("1", live.functionVersion());
        assertNotEquals("moved", live.description());

        lambda.updateAlias(r -> r.functionName(function).name("live").functionVersion("$LATEST"));
        assertEquals("$LATEST", lambda.getAlias(r -> r.functionName(function).name("live")).functionVersion());
    }

    private void notFound(Runnable call) {
        ResourceNotFoundException refusal = assertThrows(ResourceNotFoundException.class, call::run);
        assertEquals("Function not found: " + arn + ":2", refusal.awsErrorDetails().errorMessage());
    }
}
