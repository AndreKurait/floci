package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.RecursiveLoop;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class LambdaRecursionConfigIntegrationTest {

    private static final String ACCOUNT = "000000009480";
    private static final String OTHER_ACCOUNT = "000000009481";
    private static final Region REGION = Region.US_EAST_1;

    private final List<String> functions = new ArrayList<>();
    private LambdaClient client;

    @BeforeEach
    void openClient() {
        client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void cleanUp() {
        try {
            for (String name : functions) {
                client.deleteFunction(request -> request.functionName(name));
            }
        } finally {
            client.close();
        }
    }

    @Test
    void recursiveLoopIsTerminateUntilOneIsPut() {
        String name = createFunction(client);

        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void putStoresTheSettingAndGetReadsItBack() {
        String name = createFunction(client);

        assertEquals(RecursiveLoop.ALLOW, client.putFunctionRecursionConfig(
                request -> request.functionName(name).recursiveLoop(RecursiveLoop.ALLOW)).recursiveLoop());
        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());

        assertEquals(RecursiveLoop.TERMINATE, client.putFunctionRecursionConfig(
                request -> request.functionName(name).recursiveLoop(RecursiveLoop.TERMINATE)).recursiveLoop());
        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void theFunctionIsNamedByItsArnToo() {
        String name = createFunction(client);
        String arn = client.getFunctionConfiguration(request -> request.functionName(name)).functionArn();

        client.putFunctionRecursionConfig(request -> request.functionName(arn).recursiveLoop(RecursiveLoop.ALLOW));

        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(arn)).recursiveLoop());
        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void theSettingSurvivesAConfigurationUpdate() {
        String name = createFunction(client);
        client.putFunctionRecursionConfig(request -> request.functionName(name).recursiveLoop(RecursiveLoop.ALLOW));

        client.updateFunctionConfiguration(request -> request.functionName(name).description("updated"));

        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void anotherAccountsFunctionOfTheSameNameKeepsItsOwnSetting() {
        String name = createFunction(client);
        try (LambdaClient other = AwsTestClients.create(LambdaClient.builder(), OTHER_ACCOUNT, Region.US_EAST_1)) {
            createFunction(other, OTHER_ACCOUNT, name);
            try {
                client.putFunctionRecursionConfig(
                        request -> request.functionName(name).recursiveLoop(RecursiveLoop.ALLOW));

                assertEquals(RecursiveLoop.TERMINATE,
                        other.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
            } finally {
                other.deleteFunction(request -> request.functionName(name));
            }
        }
    }

    @Test
    void anotherAccountsArnDoesNotNameTheCallersFunctionOfThatName() {
        String name = createFunction(client);
        String foreignArn = "arn:aws:lambda:us-east-1:" + OTHER_ACCOUNT + ":function:" + name;

        assertThrows(ResourceNotFoundException.class, () -> client.putFunctionRecursionConfig(
                request -> request.functionName(foreignArn).recursiveLoop(RecursiveLoop.ALLOW)));
        assertThrows(ResourceNotFoundException.class,
                () -> client.getFunctionRecursionConfig(request -> request.functionName(foreignArn)));
        assertThrows(ResourceNotFoundException.class, () -> client.getFunctionRecursionConfig(
                request -> request.functionName(OTHER_ACCOUNT + ":function:" + name)));

        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void anUnknownFunctionIsNotFound() {
        assertThrows(ResourceNotFoundException.class,
                () -> client.getFunctionRecursionConfig(request -> request.functionName("no-such-function")));
        assertThrows(ResourceNotFoundException.class, () -> client.putFunctionRecursionConfig(
                request -> request.functionName("no-such-function").recursiveLoop(RecursiveLoop.ALLOW)));
    }

    @Test
    void aValueOutsideTheEnumIsRefusedAndLeavesTheSettingAlone() {
        String name = createFunction(client);

        LambdaException error = assertThrows(LambdaException.class, () -> client.putFunctionRecursionConfig(
                request -> request.functionName(name).recursiveLoop("Sometimes")));
        assertEquals(400, error.statusCode());

        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void aMissingRecursiveLoopIsRefused() {
        String name = createFunction(client);

        given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/lambda/aws4_request")
                .contentType("application/json").body("{}")
                .when().put("/2024-08-31/functions/" + name + "/recursion-config")
                .then().statusCode(400)
                .body(containsString("recursiveLoop"));
    }

    @Test
    void theResponseCarriesOnlyRecursiveLoop() {
        String name = createFunction(client);

        given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/lambda/aws4_request")
                .contentType("application/json").body("{\"RecursiveLoop\":\"Allow\"}")
                .when().put("/2024-08-31/functions/" + name + "/recursion-config")
                .then().statusCode(200)
                .body("RecursiveLoop", equalTo("Allow"))
                .body("size()", equalTo(1));
    }

    private String createFunction(LambdaClient owner) {
        String name = "recursion-config-" + UUID.randomUUID();
        createFunction(owner, ACCOUNT, name);
        functions.add(name);
        return name;
    }

    private static void createFunction(LambdaClient owner, String account, String name) {
        owner.createFunction(request -> request.functionName(name).runtime("nodejs20.x")
                .role("arn:aws:iam::" + account + ":role/lambda-role").handler("index.handler")
                .code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => ({});")))));
    }

    @Test
    void nativeSdkSettingsAreIndependentUnqualifiedAndSeparateFromFunctionConfiguration() throws Exception {
        try (LambdaClient client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION)) {
            String name = "recursion-" + UUID.randomUUID();
            String other = name + "-other";
            String arn = create(client, name, ACCOUNT);
            try {
                create(client, other, ACCOUNT);
                assertSetting(client, name, "Terminate");
                for (String setting : List.of("Allow", "Terminate", "Allow")) {
                    assertEquals(setting, client.putFunctionRecursionConfig(r -> r.functionName(name)
                            .recursiveLoop(setting)).recursiveLoopAsString());
                    for (String selector : List.of(name, ACCOUNT + ":function:" + name, arn)) {
                        assertSetting(client, selector, setting);
                    }
                    assertSetting(client, other, "Terminate");
                }
                String version = client.publishVersion(r -> r.functionName(name)).version();
                client.createAlias(r -> r.functionName(name).name("live").functionVersion(version));
                client.updateFunctionConfiguration(r -> r.functionName(name).description("unrelated update"));
                assertSetting(client, name, "Allow");
                for (String selector : List.of(name + ":" + version, name + ":live", name + ":$LATEST", arn + ":live")) {
                    assertValidation(() -> client.getFunctionRecursionConfig(r -> r.functionName(selector)));
                    assertValidation(() -> client.putFunctionRecursionConfig(r -> r.functionName(selector).recursiveLoop("Terminate")));
                }
                for (String setting : List.of("allow", "Unknown", "")) {
                    assertValidation(() -> client.putFunctionRecursionConfig(r -> r.functionName(name).recursiveLoop(setting)));
                }
                assertSetting(client, name, "Allow");
                given().header("Authorization", auth()).get("/2015-03-31/functions/" + name + "/configuration")
                        .then().statusCode(200).body("$", not(hasKey("RecursiveLoop")));
                given().header("Authorization", auth()).get("/2015-03-31/functions/" + name)
                        .then().statusCode(200).body("Configuration", not(hasKey("RecursiveLoop")));
                for (String body : List.of("[]", "null", "{", "{\"RecursiveLoop\":true}", "{\"RecursiveLoop\":{}}")) {
                    given().header("Authorization", auth()).contentType("application/json").body(body)
                            .put("/2024-08-31/functions/" + name + "/recursion-config").then().statusCode(400);
                    assertSetting(client, name, "Allow");
                }
            } finally {
                client.deleteFunction(r -> r.functionName(other));
                client.deleteFunction(r -> r.functionName(name));
            }
            assertThrows(ResourceNotFoundException.class, () -> client.getFunctionRecursionConfig(r -> r.functionName(name)));
            create(client, name, ACCOUNT);
            try {
                assertSetting(client, name, "Terminate");
            } finally {
                client.deleteFunction(r -> r.functionName(name));
            }
        }
    }

    @Test
    void nativeSdkCannotMutateAnotherAccountOrRegionThroughAnArn() throws Exception {
        String name = "recursion-scope-" + UUID.randomUUID();
        try (LambdaClient client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION);
             LambdaClient foreign = AwsTestClients.create(LambdaClient.builder(), OTHER_ACCOUNT, REGION);
             LambdaClient west = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            create(client, name, ACCOUNT);
            String foreignArn = create(foreign, name, OTHER_ACCOUNT);
            String westArn = create(west, name, ACCOUNT);
            try {
                client.putFunctionRecursionConfig(r -> r.functionName(name).recursiveLoop("Allow"));
                for (String arn : List.of(foreignArn, westArn)) {
                    assertThrows(ResourceNotFoundException.class, () -> client.getFunctionRecursionConfig(r -> r.functionName(arn)));
                    assertThrows(ResourceNotFoundException.class, () -> client.putFunctionRecursionConfig(r -> r.functionName(arn)
                            .recursiveLoop("Allow")));
                }
                assertSetting(client, name, "Allow");
                assertSetting(foreign, name, "Terminate");
                assertSetting(west, name, "Terminate");
            } finally {
                client.deleteFunction(r -> r.functionName(name));
                foreign.deleteFunction(r -> r.functionName(name));
                west.deleteFunction(r -> r.functionName(name));
            }
        }
    }

    private static String create(LambdaClient client, String name, String account) {
        return client.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler")
                .role("arn:aws:iam::" + account + ":role/recursion-test")
                .code(c -> c.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => ({});"))))).functionArn();
    }

    private static void assertSetting(LambdaClient client, String name, String setting) {
        assertEquals(setting, client.getFunctionRecursionConfig(r -> r.functionName(name)).recursiveLoopAsString());
    }

    private static void assertValidation(Runnable request) {
        LambdaException error = assertThrows(LambdaException.class, request::run);
        assertEquals(400, error.statusCode());
        assertEquals("ValidationException", error.awsErrorDetails().errorCode());
    }

    private static String auth() {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261112/us-east-1/lambda/aws4_request";
    }
}
