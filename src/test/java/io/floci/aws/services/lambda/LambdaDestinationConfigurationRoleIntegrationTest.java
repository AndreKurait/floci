package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionRequest;
import software.amazon.awssdk.services.lambda.model.EventSourcePosition;
import software.amazon.awssdk.services.lambda.model.GetFunctionConfigurationResponse;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, Lambda refuses to set a dead-letter target or a destination the function's execution role
 * may not send to, with the texts AWS's evaluation suite records, and stores nothing. A target it records no refusal
 * for is set.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaDestinationConfigurationRoleIntegrationTest {

    private static final String ACCOUNT = "585858585866";
    private static final Region REGION = Region.US_EAST_1;
    private static final List<String> READ_THE_STREAM = List.of("kinesis:DescribeStream", "kinesis:GetRecords",
            "kinesis:GetShardIterator", "kinesis:ListShards");

    /** The request that sets a target. */
    enum Request {
        CREATE_FUNCTION, UPDATE_FUNCTION, PUT_ON_SUCCESS, PUT_ON_FAILURE, UPDATE_ON_FAILURE, CREATE_MAPPING
    }

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("target-role");
    private String role;
    private IamClient iam;
    private LambdaClient lambda;

    @BeforeEach
    void createFunction() {
        role = createRole(name);
        iam = client(IamClient.builder());
        lambda = client(LambdaClient.builder());
        lambda.createFunction(function(name).build());
        cleanup.register(() -> lambda.deleteFunction(r -> r.functionName(name)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CREATE_FUNCTION | sqs    | sqs:SendMessage  | The provided execution role | SendMessage on SQS",
            "UPDATE_FUNCTION | sqs    | sqs:SendMessage  | The provided execution role | SendMessage on SQS",
            "UPDATE_FUNCTION | sns    | sns:Publish      | The provided execution role | Publish on SNS",
            "PUT_ON_FAILURE  | sqs    | sqs:SendMessage  | The function execution role | SendMessage on <ARN>",
            "PUT_ON_SUCCESS  | events | events:PutEvents | The function execution role | PutEvents on <ARN>",
            "PUT_ON_SUCCESS  | lambda | lambda:InvokeFunction | The function execution role | InvokeFunction on <ARN>",
            "PUT_ON_FAILURE  | s3     | s3:ListBucket    | The function execution role | ListBucket on S3",
            "CREATE_MAPPING  | sqs    | sqs:SendMessage  | The function execution role | SendMessage on SQS",
            "CREATE_MAPPING  | sns    | sns:Publish      | The function execution role | Publish on SNS",
    })
    void aTargetIsSetOnlyForARoleThatMaySendToIt(Request request, String service, String action, String who,
                                                 String call) {
        String target = target(service);
        allow(List.of("s3:PutObject"));

        InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                () -> set(request, target));

        assertEquals(400, refused.statusCode());
        assertEquals(who + " does not have permissions to call " + call.replace("<ARN>", target),
                refused.awsErrorDetails().errorMessage());
        assertEquals(Optional.empty(), stored(request));

        allow(List.of(action));
        set(request, target);
        assertEquals(Optional.of(target), stored(request));
    }

    @ParameterizedTest
    @CsvSource({"PUT_ON_FAILURE, sns", "UPDATE_ON_FAILURE, sqs", "CREATE_MAPPING, s3"})
    void aTargetNoRefusalIsRecordedForIsSet(Request request, String service) {
        String target = target(service);
        allow(List.of("logs:PutLogEvents"));

        set(request, target);

        assertEquals(Optional.of(target), stored(request));
    }

    /** The role an update gives the function has to be allowed, and a refused update changes nothing. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anUpdateIsDecidedByTheRoleItGives(boolean givenRoleMaySend) {
        String target = target("sqs");
        String other = createRole(name + "-other");
        String given = givenRoleMaySend ? name + "-other" : name;
        allow(given, List.of("sqs:SendMessage"));
        Runnable update = () -> lambda.updateFunctionConfiguration(r -> r.functionName(name).role(other)
                .description("changed").deadLetterConfig(d -> d.targetArn(target)));

        if (givenRoleMaySend) {
            update.run();
            assertEquals(Optional.of(target), stored(Request.UPDATE_FUNCTION));
            return;
        }
        assertThrows(InvalidParameterValueException.class, update::run);
        GetFunctionConfigurationResponse unchanged = lambda.getFunctionConfiguration(r -> r.functionName(name));
        assertEquals(role, unchanged.role());
        assertEquals("", Optional.ofNullable(unchanged.description()).orElse(""));
        assertEquals(Optional.empty(), stored(Request.UPDATE_FUNCTION));
    }

    @Test
    void theSettingsOfAVersionAreDecidedByTheRoleItWasPublishedWith() {
        String target = target("sqs");
        allow(List.of("sqs:SendMessage"));
        String version = lambda.publishVersion(r -> r.functionName(name)).version();
        String other = createRole(name + "-other");
        lambda.updateFunctionConfiguration(r -> r.functionName(name).role(other));

        assertThrows(InvalidParameterValueException.class, () -> set(Request.PUT_ON_FAILURE, target));
        lambda.putFunctionEventInvokeConfig(r -> r.functionName(name).qualifier(version)
                .destinationConfig(d -> d.onFailure(f -> f.destination(target))));

        assertEquals(target, lambda.getFunctionEventInvokeConfig(r -> r.functionName(name).qualifier(version))
                .destinationConfig().onFailure().destination());
    }

    /**
     * An update that moves the targets and the role's grant together, and then fails, is undone: the former targets are
     * put back before the role has the grant for them again.
     */
    @Test
    void aStackPutsTheFormerTargetsBackBeforeTheRolesGrant() {
        String former = target("sqs");
        String next = EnforcementFixtures.queueArn(REGION.id(), EnforcementFixtures.createQueue(cleanup,
                endpoint.getPort(), auth(ACCOUNT, "sqs"), name + "-next"));
        CloudFormationClient stacks = client(CloudFormationClient.builder());
        cleanup.register(() -> CfnStackWaits.deleteStack(stacks, name));
        CfnStackWaits.createStack(stacks, name, stackSendingTo(former, ""), "CREATE_COMPLETE");

        CfnStackWaits.updateStack(stacks, name, stackSendingTo(next, CfnStackWaits.failingResourceAfter("Settings")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(former, lambda.getFunctionConfiguration(r -> r.functionName(created()))
                .deadLetterConfig().targetArn());
        assertEquals(former, lambda.getFunctionEventInvokeConfig(r -> r.functionName(created()).qualifier("$LATEST"))
                .destinationConfig().onFailure().destination());

        CfnStackWaits.updateStack(stacks, name, stackSendingTo(next, ""), "UPDATE_COMPLETE");
        assertEquals(next, lambda.getFunctionConfiguration(r -> r.functionName(created()))
                .deadLetterConfig().targetArn());
    }

    /** A function whose dead-letter target and failure destination are the one queue its role may send to. */
    private String stackSendingTo(String queueArn, String more) {
        return """
                {"Resources": {
                  "Role": {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": %s, "Policies": [
                    {"PolicyName": "send", "PolicyDocument": %s}]}},
                  "Fn": {"Type": "AWS::Lambda::Function", "Properties": {"FunctionName": "%s",
                    "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                    "Code": {"ZipFile": "exports.handler = async () => 'ok';"},
                    "DeadLetterConfig": {"TargetArn": "%s"}}},
                  "Settings": {"Type": "AWS::Lambda::EventInvokeConfig", "Properties": {
                    "FunctionName": {"Ref": "Fn"}, "Qualifier": "$LATEST",
                    "DestinationConfig": {"OnFailure": {"Destination": "%s"}}}}%s}}
                """.formatted(IamTestPolicies.LAMBDA_TRUST_POLICY,
                policyOf(statement("Allow", "sqs:SendMessage", queueArn)), created(), queueArn, queueArn, more);
    }

    /** Makes {@code request} with {@code target}, for the function, or for a new one where it creates one. */
    private void set(Request request, String target) {
        switch (request) {
            case CREATE_FUNCTION -> {
                lambda.createFunction(function(created()).deadLetterConfig(d -> d.targetArn(target)).build());
                cleanup.register(() -> lambda.deleteFunction(r -> r.functionName(created())));
            }
            case UPDATE_FUNCTION -> lambda.updateFunctionConfiguration(
                    r -> r.functionName(name).deadLetterConfig(d -> d.targetArn(target)));
            case PUT_ON_SUCCESS -> lambda.putFunctionEventInvokeConfig(r -> r.functionName(name)
                    .destinationConfig(d -> d.onSuccess(s -> s.destination(target))));
            case PUT_ON_FAILURE -> lambda.putFunctionEventInvokeConfig(r -> r.functionName(name)
                    .destinationConfig(d -> d.onFailure(f -> f.destination(target))));
            case UPDATE_ON_FAILURE -> {
                lambda.putFunctionEventInvokeConfig(r -> r.functionName(name).maximumRetryAttempts(1));
                lambda.updateFunctionEventInvokeConfig(r -> r.functionName(name)
                        .destinationConfig(d -> d.onFailure(f -> f.destination(target))));
            }
            case CREATE_MAPPING -> {
                String uuid = lambda.createEventSourceMapping(r -> r.functionName(name).enabled(false)
                        .eventSourceArn(stream()).startingPosition(EventSourcePosition.TRIM_HORIZON)
                        .destinationConfig(d -> d.onFailure(f -> f.destination(target)))).uuid();
                cleanup.register(() -> lambda.deleteEventSourceMapping(r -> r.uuid(uuid)));
            }
        }
    }

    /** The target {@code request} has stored, if any. */
    private Optional<String> stored(Request request) {
        return switch (request) {
            case CREATE_FUNCTION -> found(() -> lambda.getFunctionConfiguration(r -> r.functionName(created()))
                    .deadLetterConfig().targetArn());
            case UPDATE_FUNCTION -> Optional.ofNullable(lambda.getFunctionConfiguration(r -> r.functionName(name))
                    .deadLetterConfig()).map(config -> config.targetArn());
            case PUT_ON_SUCCESS -> found(() -> lambda.getFunctionEventInvokeConfig(r -> r.functionName(name))
                    .destinationConfig().onSuccess().destination());
            case PUT_ON_FAILURE, UPDATE_ON_FAILURE -> found(() -> lambda.getFunctionEventInvokeConfig(
                    r -> r.functionName(name)).destinationConfig().onFailure().destination());
            case CREATE_MAPPING -> lambda.listEventSourceMappings(r -> r.functionName(name)).eventSourceMappings()
                    .stream().map(mapping -> mapping.destinationConfig().onFailure().destination()).findFirst();
        };
    }

    private static Optional<String> found(Supplier<String> read) {
        try {
            return Optional.of(read.get());
        } catch (ResourceNotFoundException absent) {
            return Optional.empty();
        }
    }

    private String created() {
        return name + "-new";
    }

    private CreateFunctionRequest.Builder function(String functionName) {
        return CreateFunctionRequest.builder().functionName(functionName).runtime("nodejs22.x")
                .handler("index.handler").role(role).code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';"))));
    }

    /** A target of {@code service} in the function's account; its ARN. */
    private String target(String service) {
        int port = endpoint.getPort();
        return switch (service) {
            case "sqs" -> EnforcementFixtures.queueArn(REGION.id(),
                    EnforcementFixtures.createQueue(cleanup, port, auth(ACCOUNT, "sqs"), name));
            case "sns" -> EnforcementFixtures.createTopic(cleanup, port, auth(ACCOUNT, "sns"), name);
            case "s3" -> {
                EnforcementFixtures.createBucket(cleanup, port, auth(ACCOUNT, "s3"), name);
                yield "arn:aws:s3:::" + name;
            }
            case "events" -> {
                EventBridgeClient events = client(EventBridgeClient.builder());
                cleanup.register(() -> events.deleteEventBus(r -> r.name(name)));
                yield events.createEventBus(r -> r.name(name)).eventBusArn();
            }
            case "lambda" -> {
                String target = lambda.createFunction(function(created()).build()).functionArn();
                cleanup.register(() -> lambda.deleteFunction(r -> r.functionName(created())));
                yield target;
            }
            default -> throw new IllegalArgumentException(service);
        };
    }

    /** The stream a mapping reads, made when first asked for; its ARN. */
    private String stream() {
        KinesisClient kinesis = client(KinesisClient.builder());
        if (kinesis.listStreams().streamNames().stream().noneMatch(name::equals)) {
            kinesis.createStream(r -> r.streamName(name).shardCount(1));
            cleanup.register(() -> kinesis.deleteStream(r -> r.streamName(name)));
        }
        return "arn:aws:kinesis:" + REGION.id() + ":" + ACCOUNT + ":stream/" + name;
    }

    private String createRole(String roleName) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", roleName,
                IamTestPolicies.LAMBDA_TRUST_POLICY, IamTestPolicies.EMPTY_POLICY_DOCUMENT);
    }

    private void allow(List<String> actions) {
        allow(name, actions);
    }

    /** Allows the role {@code actions} on everything, beside reading a stream. */
    private void allow(String roleName, List<String> actions) {
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("p").policyDocument(
                policyOf(statement("Allow", READ_THE_STREAM, "*") + "," + statement("Allow", actions, "*"))));
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder) {
        C client = AwsTestClients.create(builder, ACCOUNT, REGION, endpoint);
        cleanup.register(client::close);
        return client;
    }
}
