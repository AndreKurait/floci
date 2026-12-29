package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.memorydb.MemoryDbClient;
import software.amazon.awssdk.services.memorydb.model.Parameter;
import software.amazon.awssdk.services.memorydb.model.ParameterGroup;
import software.amazon.awssdk.services.memorydb.model.ParameterGroupNotFoundException;
import software.amazon.awssdk.services.memorydb.model.Tag;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The parameter groups and IAM users of a test that runs with signature checks and IAM enforcement, all in the default
 * account, whose root key alone has a secret such a test knows. Both are removed after the test.
 */
final class MemoryDbGroupFixture implements AfterEachCallback {

    static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final AwsCredentials ROOT = AwsBasicCredentials.create("test", "test");

    private final PartitionCleanup cleanup = PartitionCleanup.strict();
    private final List<SdkClient> clients = new ArrayList<>();
    private final Region iamRegion;
    private Region region;
    private IamClient iam;
    private MemoryDbClient root;

    /** Everything the API shows of a parameter group. */
    record Snapshot(ParameterGroup group, Map<String, Parameter> parameters, Map<String, String> tags) {}

    /** What a call was answered with; the code is empty when it succeeded. */
    record Answer(int status, String errorCode, String message) {}

    record User(String name, String arn, AwsRequestSigner signer, MemoryDbClient client) {}

    MemoryDbGroupFixture(Region region) {
        this.iamRegion = region;
        this.region = region;
    }

    /** Has the groups in {@code region}, while the users are made as before; called before anything else. */
    void in(Region region) {
        this.region = region;
    }

    static URI endpoint() {
        return URI.create("http://localhost:" + RestAssured.port + "/");
    }

    IamClient iam() {
        if (iam == null) {
            iam = AwsTestClients.create(IamClient.builder(), ROOT, iamRegion, endpoint());
            clients.add(iam);
        }
        return iam;
    }

    MemoryDbClient root() {
        if (root == null) {
            root = client(ROOT);
        }
        return root;
    }

    MemoryDbClient client(AwsCredentials credentials) {
        MemoryDbClient client = AwsTestClients.create(MemoryDbClient.builder(), credentials, region, endpoint());
        clients.add(client);
        return client;
    }

    /** Runs {@code step} after the test, before what was made earlier is removed. */
    void afterwards(Runnable step) {
        cleanup.register(step);
    }

    /** A name for a group, which is gone after the test, whoever made it. */
    String name() {
        String name = "group-" + UUID.randomUUID().toString().replace("-", "");
        afterwards(() -> {
            try {
                root().deleteParameterGroup(request -> request.parameterGroupName(name));
            } catch (ParameterGroupNotFoundException missing) {
                assertEquals(400, missing.statusCode());
            }
            assertTrue(group(name).isEmpty(), name);
        });
        return name;
    }

    String arn(String name) {
        return arn("aws", name);
    }

    String arn(String partition, String name) {
        return "arn:" + partition + ":memorydb:" + region.id() + ":" + ACCOUNT + ":parametergroup/" + name;
    }

    ParameterGroup create(String name, Tag... tags) {
        return root().createParameterGroup(request -> request.parameterGroupName(name).family("memorydb_redis6")
                .tags(tags)).parameterGroup();
    }

    /** A new user whose only policy has {@code statements}. */
    @SafeVarargs
    final User user(Map<String, ?>... statements) {
        String name = "memory-user-" + UUID.randomUUID();
        String arn = iam().createUser(request -> request.userName(name)).user().arn();
        afterwards(() -> iam().deleteUser(request -> request.userName(name)));
        iam().putUserPolicy(request -> request.userName(name).policyName("access")
                .policyDocument(policy(statements)));
        afterwards(() -> iam().deleteUserPolicy(request -> request.userName(name).policyName("access")));
        AccessKey key = iam().createAccessKey(request -> request.userName(name)).accessKey();
        afterwards(() -> iam().deleteAccessKey(request -> request.userName(name).accessKeyId(key.accessKeyId())));
        return new User(name, arn,
                AwsRequestSigner.signedAs(key.accessKeyId(), key.secretAccessKey(), "memorydb").inRegion(region.id()),
                client(AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey())));
    }

    /** A client that calls as a new {@link #user}. */
    @SafeVarargs
    final MemoryDbClient caller(Map<String, ?>... statements) {
        return user(statements).client();
    }

    Optional<ParameterGroup> group(String name) {
        try {
            List<ParameterGroup> groups = root().describeParameterGroups(request -> request.parameterGroupName(name))
                    .parameterGroups();
            assertEquals(1, groups.size());
            return Optional.of(groups.getFirst());
        } catch (ParameterGroupNotFoundException missing) {
            assertEquals(400, missing.statusCode());
            return Optional.empty();
        }
    }

    Optional<Snapshot> snapshot(String name) {
        return group(name).map(group -> {
            Map<String, Parameter> parameters = root().describeParameters(
                    request -> request.parameterGroupName(name).maxResults(100)).parameters().stream()
                    .collect(Collectors.toMap(Parameter::name, Function.identity()));
            assertFalse(parameters.isEmpty());
            return new Snapshot(group, parameters, tags(name, group.arn()));
        });
    }

    private Map<String, String> tags(String name, String arn) {
        return root().listTags(request -> request.resourceArn(arn)).tagList().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    /** The call of {@code operation} on the group or the ARN, with values no other step of a test uses. */
    static SdkResponse invoke(MemoryDbClient client, String operation, String name, String arn) {
        return switch (operation) {
            case "CreateParameterGroup" -> client.createParameterGroup(request ->
                    request.parameterGroupName(name).family("memorydb_redis6"));
            case "DeleteParameterGroup" -> client.deleteParameterGroup(request -> request.parameterGroupName(name));
            case "DescribeParameterGroups" ->
                    client.describeParameterGroups(request -> request.parameterGroupName(name));
            case "DescribeParameters" -> client.describeParameters(request -> request.parameterGroupName(name));
            case "UpdateParameterGroup" -> setTimeout(client, name, "30");
            case "ResetParameterGroup" -> client.resetParameterGroup(request ->
                    request.parameterGroupName(name).allParameters(true));
            case "ListTags" -> client.listTags(request -> request.resourceArn(arn));
            case "TagResource" -> client.tagResource(request -> request.resourceArn(arn).tags(tag("mode", "red")));
            case "UntagResource" -> client.untagResource(request -> request.resourceArn(arn).tagKeys("mode"));
            default -> throw new IllegalArgumentException(operation);
        };
    }

    static SdkResponse setTimeout(MemoryDbClient client, String name, String value) {
        return client.updateParameterGroup(request -> request.parameterGroupName(name).parameterNameValues(
                parameter -> parameter.parameterName("timeout").parameterValue(value)));
    }

    static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    static Answer answer(Supplier<? extends SdkResponse> call) {
        try {
            return new Answer(call.get().sdkHttpResponse().statusCode(), "", "");
        } catch (AwsServiceException refused) {
            return new Answer(refused.statusCode(), refused.awsErrorDetails().errorCode(),
                    refused.awsErrorDetails().errorMessage());
        }
    }

    /** The answer to the same operation in JSON 1.1, which the SDK no longer sends. */
    static Answer json(User user, String operation, Map<String, ?> body) {
        Response response = given().filter(user.signer()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AmazonMemoryDB." + operation).body(MAPPER.writeValueAsBytes(body)).post("/");
        JsonNode answer = MAPPER.readTree(response.asString());
        return new Answer(response.statusCode(), answer.path("__type").asString(), answer.path("Message").asString());
    }

    /** Asserts that IAM refused {@code operation} with {@code status}. */
    static void assertDenied(int status, String operation, Answer answer) {
        assertEquals(status, answer.status(), answer::toString);
        assertEquals("AccessDeniedException", answer.errorCode());
        assertTrue(answer.message().contains("memorydb:" + operation), answer.message());
    }

    static void assertDenied(String operation, Supplier<? extends SdkResponse> call) {
        assertDenied(403, operation, answer(call));
    }

    static Map<String, Object> allow(String action, String resource) {
        return Map.of("Effect", "Allow", "Action", action, "Resource", resource);
    }

    static Map<String, Object> allow(String action, String resource, Map<String, ?> condition) {
        return Map.of("Effect", "Allow", "Action", action, "Resource", resource, "Condition", condition);
    }

    static Map<String, Object> deny(String action, String resource) {
        return Map.of("Effect", "Deny", "Action", action, "Resource", resource);
    }

    static Map<String, Object> deny(String action, String resource, Map<String, ?> condition) {
        return Map.of("Effect", "Deny", "Action", action, "Resource", resource, "Condition", condition);
    }

    @SafeVarargs
    static String policy(Map<String, ?>... statements) {
        return MAPPER.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(statements)));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        try {
            cleanup.afterEach(context);
        } finally {
            clients.forEach(SdkClient::close);
        }
    }
}
