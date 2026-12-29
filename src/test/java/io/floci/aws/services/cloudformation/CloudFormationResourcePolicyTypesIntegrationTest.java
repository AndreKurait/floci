package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourcePolicy;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.RegistryPolicyNotFoundException;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.s3vectors.model.NotFoundException;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The types that put one resource policy on a resource the stack need not own, on the account's ECR registry or in
 * CloudWatch Logs under a name, as far as the caller of the stack operation may do so through the service.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationResourcePolicyTypesIntegrationTest extends CloudFormationEnforcementFixture {

    private static final Region REGION = Region.US_EAST_1;

    enum Kind {
        SECRET("AWS::SecretsManager::ResourcePolicy", "SecretId", "ResourcePolicy", "secretsmanager:PutResourcePolicy",
                "secretsmanager:DeleteResourcePolicy", "secretsmanager:GetSecretValue",
                "secretsmanager:DescribeSecret"),
        QUEUE("AWS::SQS::QueueInlinePolicy", "Queue", "PolicyDocument", "sqs:SetQueueAttributes",
                "sqs:SetQueueAttributes", "sqs:SendMessage", "sqs:ReceiveMessage"),
        TOPIC("AWS::SNS::TopicInlinePolicy", "TopicArn", "PolicyDocument", "sns:SetTopicAttributes",
                "sns:SetTopicAttributes", "sns:Publish", "sns:Subscribe"),
        LOGS("AWS::Logs::ResourcePolicy", "PolicyName", "PolicyDocument", "logs:PutResourcePolicy",
                "logs:DeleteResourcePolicy", "logs:PutLogEvents", "logs:CreateLogStream"),
        STREAM("AWS::Kinesis::ResourcePolicy", "ResourceArn", "ResourcePolicy", "kinesis:PutResourcePolicy",
                "kinesis:DeleteResourcePolicy", "kinesis:PutRecord", "kinesis:DescribeStreamSummary"),
        VECTOR_BUCKET("AWS::S3Vectors::VectorBucketPolicy", "VectorBucketArn", "Policy",
                "s3vectors:PutVectorBucketPolicy", "s3vectors:DeleteVectorBucketPolicy", "s3vectors:GetVectorBucket",
                "s3vectors:ListIndexes"),
        REGISTRY("AWS::ECR::RegistryPolicy", null, "PolicyText", "ecr:PutRegistryPolicy", "ecr:DeleteRegistryPolicy",
                "ecr:ReplicateImage", "ecr:CreateRepository"),
        GUARDRAIL("AWS::Bedrock::ResourcePolicy", "ResourceArn", "PolicyDocument", "bedrock:PutResourcePolicy",
                "bedrock:DeleteResourcePolicy", "bedrock:ApplyGuardrail", "bedrock:GetGuardrail"),
        AGENT_CORE("AWS::BedrockAgentCore::ResourcePolicy", "ResourceArn", "Policy",
                "bedrock-agentcore:PutResourcePolicy", "bedrock-agentcore:DeleteResourcePolicy",
                "bedrock-agentcore:InvokeGateway", "bedrock-agentcore:GetGateway"),
        LAMBDA("AWS::Lambda::ResourcePolicy", "ResourceArn", "PolicyDocument", "lambda:PutResourcePolicy",
                "lambda:DeleteResourcePolicy", "lambda:InvokeFunction", "lambda:GetFunction"),
        EVENT_BUS("AWS::EventsV2::ResourcePolicy", "EventBusArn", "PolicyDocument", "events:PutResourcePolicy",
                "events:DeleteResourcePolicy", "events:PutEvents", "events:ListRules");

        final String type;
        final String target;
        final String document;
        final String put;
        final String delete;
        final String first;
        final String second;

        Kind(String type, String target, String document, String put, String delete, String first, String second) {
            this.type = type;
            this.target = target;
            this.document = document;
            this.put = put;
            this.delete = delete;
            this.first = first;
            this.second = second;
        }
    }

    private SecretsManagerClient secrets;
    private SqsClient queues;
    private SnsClient topics;
    private CloudWatchLogsClient logs;
    private KinesisClient streams;
    private S3VectorsClient vectors;
    private EcrClient registry;
    private BedrockClient guardrails;
    private LambdaClient functions;
    private EventBridgeV2Client events;

    @BeforeEach
    void clients() {
        secrets = AwsTestClients.create(SecretsManagerClient.builder(), account, REGION, baseUri);
        queues = AwsTestClients.create(SqsClient.builder(), account, REGION, baseUri);
        topics = AwsTestClients.create(SnsClient.builder(), account, REGION, baseUri);
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, REGION, baseUri);
        streams = AwsTestClients.create(KinesisClient.builder(), account, REGION, baseUri);
        vectors = AwsTestClients.create(S3VectorsClient.builder(), account, REGION, baseUri);
        registry = AwsTestClients.create(EcrClient.builder(), account, REGION, baseUri);
        guardrails = AwsTestClients.create(BedrockClient.builder(), account, REGION, baseUri);
        functions = AwsTestClients.create(LambdaClient.builder(), account, REGION, baseUri);
        events = AwsTestClients.create(EventBridgeV2Client.builder(), account, REGION, baseUri);
    }

    @AfterEach
    void closeClients() {
        List.<SdkClient>of(secrets, queues, topics, logs, streams, vectors, registry, guardrails, functions, events)
                .forEach(SdkClient::close);
    }

    /** The caller may put and take off this policy on these two resources, and nothing else in the service. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void theDocumentedPermissionsPutChangeMoveAndDeleteThePolicy(Kind kind) {
        String one = target(kind, "one");
        String two = target(kind, "two");
        Map<String, String> caller = caller(STACKS_ONLY, "{\"Effect\":\"Allow\",\"Action\":[\"" + kind.put + "\",\""
                + kind.delete + "\"],\"Resource\":[\"" + arn(kind, one) + "\",\"" + arn(kind, two) + "\"]}");

        deploy("CreateStack", caller, template(kind, one, kind.first), "CREATE_COMPLETE");
        assertHolds(kind, one, kind.first);
        deploy("UpdateStack", caller, template(kind, one, kind.second), "UPDATE_COMPLETE");
        assertHolds(kind, one, kind.second);
        if (kind.target != null) {
            deploy("UpdateStack", caller, template(kind, two, kind.second), "UPDATE_COMPLETE");
            assertHolds(kind, two, kind.second);
            assertNull(policy(kind, one));
        }

        deleteStack(caller);
        assertNull(policy(kind, two));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aCallerWithoutTheRightPutsNoPolicy(Kind kind) {
        String one = target(kind, "one");

        assertCreateRefused(caller(STACKS_ONLY), template(kind, one, kind.first), kind.put, arn(kind, one));

        assertNull(policy(kind, one));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedChangeKeepsTheEarlierPolicy(Kind kind) {
        String one = target(kind, "one");
        deploy("CreateStack", root, template(kind, one, kind.first), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY), template(kind, one, kind.second), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString(CfnStackWaits.spelled(kind.put)));
        assertHolds(kind, one, kind.first);
    }

    /** A later resource fails, so what the update did to the policy is undone, in place or as a replacement. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aFailedUpdatePutsTheEarlierPolicyBack(Kind kind) {
        String one = target(kind, "one");
        String two = target(kind, "two");
        deploy("CreateStack", root, template(kind, one, kind.first), "CREATE_COMPLETE");

        for (String target : new String[] {one, two}) {
            String failing = template(kind, target, kind.second)
                    .replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Resource") + "}}");
            deploy("UpdateStack", root, failing, "UPDATE_ROLLBACK_COMPLETE");
            assertHolds(kind, one, kind.first);
        }
        if (kind.target != null) {
            assertNull(policy(kind, two));
        }
    }

    /**
     * The caller may put the policy on the new target but not delete the old one's, so the move is refused before it
     * writes: the old target keeps its policy and the new one has none.
     */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = {"LAMBDA", "EVENT_BUS"})
    void aMoveThatMayNotDeleteThePolicyOfTheOldTargetIsRefusedWhole(Kind kind) {
        String one = target(kind, "one");
        String two = target(kind, "two");
        deploy("CreateStack", root, template(kind, one, kind.first), "CREATE_COMPLETE");
        Map<String, String> caller = caller(STACKS_ONLY,
                "{\"Effect\":\"Allow\",\"Action\":\"" + kind.put + "\",\"Resource\":\"" + arn(kind, two) + "\"}");

        deploy("UpdateStack", caller, template(kind, two, kind.second), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString(CfnStackWaits.spelled(kind.delete)));
        assertHolds(kind, one, kind.first);
        assertNull(policy(kind, two));
    }

    /** Lambda's PutResourcePolicy replaces the policy of a function, which the type documents, so it overwrites. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, mode = EnumSource.Mode.EXCLUDE, names = "LAMBDA")
    void aPolicyThatIsThereIsNotOverwrittenOrDeleted(Kind kind) {
        String one = target(kind, "one");
        put(kind, one, document(kind, one, kind.first));

        deploy("CreateStack", root, template(kind, one, kind.second), "ROLLBACK_COMPLETE");

        assertEquals("Resource of type '" + kind.type + "' with identifier '" + one + "' already exists.",
                CfnStackWaits.failedResourceReason(stack, root.get("Authorization")));
        assertHolds(kind, one, kind.first);
    }

    /** What the template names: a new resource, or for CloudWatch Logs the name of a policy. The registry has none. */
    private String target(Kind kind, String which) {
        String name = which + "-" + suffix;
        return switch (kind) {
            case SECRET -> {
                String arn = secrets.createSecret(request -> request.name(name).secretString("value")).arn();
                cleanup.register(() -> secrets.deleteSecret(request -> request.secretId(arn)
                        .forceDeleteWithoutRecovery(true)));
                yield arn;
            }
            case QUEUE -> {
                String url = queues.createQueue(request -> request.queueName(name)).queueUrl();
                cleanup.register(() -> queues.deleteQueue(request -> request.queueUrl(url)));
                yield url;
            }
            case TOPIC -> {
                String arn = topics.createTopic(request -> request.name(name)).topicArn();
                cleanup.register(() -> topics.deleteTopic(request -> request.topicArn(arn)));
                yield arn;
            }
            case LOGS -> name;
            case STREAM -> {
                streams.createStream(request -> request.streamName(name).shardCount(1));
                cleanup.register(() -> streams.deleteStream(request -> request.streamName(name)));
                yield streams.waiter().waitUntilStreamExists(request -> request.streamName(name)).matched().response()
                        .orElseThrow().streamDescription().streamARN();
            }
            case VECTOR_BUCKET -> {
                String arn = vectors.createVectorBucket(request -> request.vectorBucketName(name)).vectorBucketArn();
                cleanup.register(() -> vectors.deleteVectorBucket(request -> request.vectorBucketArn(arn)));
                yield arn;
            }
            case REGISTRY -> account;
            case GUARDRAIL -> {
                String arn = guardrails.createGuardrail(request -> request.name(name).blockedInputMessaging("in")
                        .blockedOutputsMessaging("out").wordPolicyConfig(words -> words
                                .wordsConfig(word -> word.text("secret")))).guardrailArn();
                cleanup.register(() -> guardrails.deleteGuardrail(request -> request.guardrailIdentifier(arn)));
                yield arn;
            }
            case AGENT_CORE -> "arn:aws:bedrock-agentcore:" + REGION.id() + ":" + account + ":gateway/" + name;
            case LAMBDA -> {
                String role = EnforcementFixtures.createLambdaRole(cleanup, port(), account);
                String arn = functions.createFunction(request -> request.functionName(name).runtime("nodejs22.x")
                        .handler("index.handler").role(role).code(code -> code.zipFile(SdkBytes.fromByteArray(
                                LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 1;"))))).functionArn();
                cleanup.register(() -> functions.deleteFunction(request -> request.functionName(name)));
                yield arn;
            }
            case EVENT_BUS -> {
                String arn = events.createEventBus(request -> request.name(name)).eventBusArn();
                cleanup.register(() -> events.deleteEventBus(request -> request.eventBusArn(arn)));
                yield arn;
            }
        };
    }

    private String arn(Kind kind, String target) {
        return switch (kind) {
            case QUEUE -> "arn:aws:sqs:" + REGION.id() + ":" + account + ":"
                    + target.substring(target.lastIndexOf('/') + 1);
            case LOGS, REGISTRY -> "*";
            default -> target;
        };
    }

    private String policy(Kind kind, String target) {
        return switch (kind) {
            case SECRET -> {
                // Secrets Manager answers with the policy laid out over several lines.
                String policy = secrets.getResourcePolicy(request -> request.secretId(target)).resourcePolicy();
                yield policy == null ? null : JacksonConfig.jsonMapper().readTree(policy).toString();
            }
            case QUEUE -> queues.getQueueAttributes(request -> request.queueUrl(target)
                    .attributeNames(QueueAttributeName.POLICY)).attributes().get(QueueAttributeName.POLICY);
            case TOPIC -> {
                String policy = topics.getTopicAttributes(request -> request.topicArn(target)).attributes()
                        .get("Policy");
                yield policy.contains("__default_statement_ID") ? null : policy;
            }
            case LOGS -> logs.describeResourcePolicies().resourcePolicies().stream()
                    .filter(policy -> target.equals(policy.policyName())).map(ResourcePolicy::policyDocument)
                    .findFirst().orElse(null);
            case STREAM -> {
                String policy = streams.getResourcePolicy(request -> request.resourceARN(target)).policy();
                yield "{}".equals(policy) ? null : policy;
            }
            case VECTOR_BUCKET -> {
                try {
                    yield vectors.getVectorBucketPolicy(request -> request.vectorBucketArn(target)).policy();
                } catch (NotFoundException e) {
                    yield null;
                }
            }
            case REGISTRY -> {
                try {
                    yield registry.getRegistryPolicy(request -> { }).policyText();
                } catch (RegistryPolicyNotFoundException e) {
                    yield null;
                }
            }
            case GUARDRAIL -> guardrails.getResourcePolicy(request -> request.resourceArn(target)).resourcePolicy();
            case AGENT_CORE -> agentCore().get("/resourcepolicy/" + target).then().extract().path("policy");
            case LAMBDA -> {
                try {
                    yield functions.getPolicy(request -> request.functionName(target)).policy();
                } catch (ResourceNotFoundException e) {
                    yield null;
                }
            }
            case EVENT_BUS -> {
                try {
                    yield events.getResourcePolicy(request -> request.resourceArn(target)).policyDocument();
                } catch (AwsServiceException e) {
                    if (!"ResourceNotFoundException".equals(e.awsErrorDetails().errorCode())) {
                        throw e;
                    }
                    yield null;
                }
            }
        };
    }

    private void put(Kind kind, String target, String document) {
        switch (kind) {
            case SECRET -> secrets.putResourcePolicy(request -> request.secretId(target).resourcePolicy(document));
            case QUEUE -> queues.setQueueAttributes(request -> request.queueUrl(target)
                    .attributes(Map.of(QueueAttributeName.POLICY, document)));
            case TOPIC -> topics.setTopicAttributes(request -> request.topicArn(target).attributeName("Policy")
                    .attributeValue(document));
            case LOGS -> logs.putResourcePolicy(request -> request.policyName(target).policyDocument(document));
            case STREAM -> streams.putResourcePolicy(request -> request.resourceARN(target).policy(document));
            case VECTOR_BUCKET -> vectors.putVectorBucketPolicy(request -> request.vectorBucketArn(target)
                    .policy(document));
            case REGISTRY -> registry.putRegistryPolicy(request -> request.policyText(document));
            case GUARDRAIL -> guardrails.putResourcePolicy(request -> request.resourceArn(target)
                    .resourcePolicy(document));
            case AGENT_CORE -> agentCore().body(Map.of("policy", document)).put("/resourcepolicy/" + target)
                    .then().statusCode(201);
            case LAMBDA -> functions.putResourcePolicy(request -> request.resourceArn(target).policy(document));
            case EVENT_BUS -> events.putResourcePolicy(request -> request.resourceArn(target)
                    .policyDocument(document));
        }
    }

    /** The SDK of the tests has no client for the control plane of Bedrock AgentCore. */
    private RequestSpecification agentCore() {
        return given().port(port()).header("Authorization", auth(account, "bedrock-agentcore"))
                .contentType("application/json");
    }

    /** Lambda reads a policy back under its own id and layout, so the statement's action says which one it holds. */
    private void assertHolds(Kind kind, String target, String action) {
        if (kind == Kind.LAMBDA) {
            assertThat(policy(kind, target), containsString("\"Action\":\"" + action + "\""));
        } else {
            assertEquals(document(kind, target, action), policy(kind, target));
        }
    }

    private String template(Kind kind, String target, String action) {
        String document = document(kind, target, action);
        if (kind == Kind.AGENT_CORE) {
            document = "\"" + document.replace("\"", "\\\"") + "\"";
        }
        return resource(kind.type, (kind.target == null ? "" : "\"" + kind.target + "\":\"" + target + "\",")
                + "\"" + kind.document + "\":" + document);
    }

    /**
     * Bedrock takes a policy of a guardrail only for the guardrail itself and its own account, Lambda takes a
     * statement only for the function it is put on, and an event bus keeps an account as its root.
     */
    private String document(Kind kind, String target, String action) {
        boolean guardrail = kind == Kind.GUARDRAIL;
        String holder = guardrail ? account : "222222222222";
        String principal = guardrail || kind == Kind.EVENT_BUS ? "arn:aws:iam::" + holder + ":root" : holder;
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principal + "\"},\"Action\":\"" + action + "\",\"Resource\":\""
                + (guardrail || kind == Kind.LAMBDA || kind == Kind.EVENT_BUS ? target : "*") + "\"}]}";
    }
}
