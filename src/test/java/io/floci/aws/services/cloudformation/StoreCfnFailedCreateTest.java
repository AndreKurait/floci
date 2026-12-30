package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.DynamoDbServiceConfig.NativeEngine;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.eks.EksAccessEntryService;
import io.floci.aws.services.eks.EksClusterManager;
import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.opensearch.OpenSearchConnectionStore;
import io.floci.aws.services.opensearch.OpenSearchDomainKeys;
import io.floci.aws.services.opensearch.OpenSearchDomainManager;
import io.floci.aws.services.opensearch.OpenSearchPackageStore;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.OpenSearchSettingAccess;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** A new store of data that the stack cannot finish goes again, but never another one that has its name by then. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class StoreCfnFailedCreateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** A type, a method that is called once it is created, which of the calls is meant, the template. */
    private static final String CASES = """
            SQS::Queue | tagQueue | 1 | "QueueName":"data","Tags":[{"Key":"env","Value":"test"}]
            Kinesis::Stream | enableEnhancedMonitoring | 1 | \
            "Name":"data","ShardCount":1,"DesiredShardLevelMetrics":["IncomingBytes"]
            Logs::LogGroup | putResourcePolicy | 1 | "LogGroupName":"data","DeletionProtectionEnabled":true,\
            "ResourcePolicyDocument":{"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
            "Principal":{"Service":"delivery.logs.amazonaws.com"},"Action":"logs:PutLogEvents","Resource":"*"}]}
            ECR::Repository | putLifecyclePolicy | 1 | "RepositoryName":"data",\
            "LifecyclePolicy":{"LifecyclePolicyText":"{\\"rules\\":[{\\"rulePriority\\":1,\
            \\"selection\\":{\\"tagStatus\\":\\"any\\",\\"countType\\":\\"imageCountMoreThan\\",\\"countNumber\\":5},\
            \\"action\\":{\\"type\\":\\"expire\\"}}]}"}
            DynamoDB::Table | updateTimeToLive | 1 | "TableName":"data","BillingMode":"PAY_PER_REQUEST",\
            "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],\
            "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],\
            "TimeToLiveSpecification":{"AttributeName":"ttl","Enabled":true}
            OpenSearchService::Domain | endpointHost | 2 | "DomainName":"data"
            EKS::Cluster | stackEndpoint | 2 | "Name":"data","RoleArn":"arn:aws:iam::000000000000:role/eks"
            """;
    private SqsService queues;
    private KinesisService streams;
    private CloudWatchLogsService logs;
    private EcrService repositories;
    private DynamoDbService tables;
    private OpenSearchService domains;
    private EksService clusters;
    /** The method at which another client does something, how often it is called until then, and whether it fails. */
    private String method;
    private int calls;
    private Runnable before;
    private boolean refused;
    private Object other;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        when(config.services().opensearch().mock()).thenReturn(true);
        when(config.services().eks().mock()).thenReturn(true);
        when(config.services().ecr().enabled()).thenReturn(true);
        when(config.services().dynamodb().backend()).thenReturn("native");
        when(config.services().dynamodb().nativeEngine()).thenReturn(NativeEngine.V2);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        queues = watched(SqsService.class, new SqsService(storage, config, regions, null));
        streams = watched(KinesisService.class, new KinesisService(storage, regions));
        logs = watched(CloudWatchLogsService.class, new CloudWatchLogsService(storage, config, regions, null, null));
        EcrRegistryManager registry = mock(EcrRegistryManager.class);
        when(registry.tryEnsureStarted()).thenReturn(true);
        when(registry.internalRepoName(anyString(), anyString(), anyString())).thenReturn("data");
        repositories = watched(EcrService.class, new EcrService(storage, registry, config, regions));
        tables = watched(DynamoDbService.class, new DynamoDbService(storage, regions, null, null, null, MAPPER, config));
        domains = watched(OpenSearchService.class, new OpenSearchService(storage, config, regions,
                mock(OpenSearchDomainManager.class), mock(OpenSearchSettingAccess.class),
                mock(OpenSearchDomainKeys.class), new OpenSearchConnectionStore(storage),
                new OpenSearchPackageStore(storage)));
        clusters = watched(EksService.class, new EksService(storage, config, regions, mock(EksClusterManager.class),
                null, new EksOidcService(storage, MAPPER), mock(EksAccessEntryService.class), null, null, null));
    }

    private <T> T watched(Class<T> type, T service) {
        return mock(type, withSettings().spiedInstance(service).defaultAnswer(this::answer));
    }

    private Object answer(InvocationOnMock call) throws Throwable {
        if (call.getMethod().getName().equals(method) && --calls == 0) {
            method = null;
            before.run();
            if (refused) {
                throw new AwsException("ValidationException", "refused", 400);
            }
        }
        return call.callRealMethod();
    }

    private void delete(String type) {
        switch (type) {
            case "SQS::Queue" -> queues.deleteQueue(queues.getQueueUrl("data", REGION), REGION);
            case "Kinesis::Stream" -> streams.deleteStream("data", REGION);
            case "Logs::LogGroup" -> {
                logs.putLogGroupDeletionProtection("data", false, REGION);
                logs.deleteLogGroup("data", REGION);
            }
            case "ECR::Repository" -> repositories.deleteRepository("data", null, true, REGION);
            case "DynamoDB::Table" -> tables.deleteTable("data", REGION);
            case "OpenSearchService::Domain" -> domains.deleteDomain("data", REGION);
            default -> clusters.deleteCluster("data");
        }
    }

    private void make(String type) {
        switch (type) {
            case "SQS::Queue" -> queues.createQueue("data", null, REGION);
            case "Kinesis::Stream" -> streams.createStream("data", 1, REGION);
            case "Logs::LogGroup" -> logs.createLogGroup("data", null, null, REGION);
            case "ECR::Repository" ->
                    repositories.createRepository("data", null, null, null, null, null, Map.of(), REGION);
            case "DynamoDB::Table" -> tables.createTable("data", List.of(new KeySchemaElement("pk", "HASH")),
                    List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
            case "OpenSearchService::Domain" -> domains.createDomain("data", null, null, null, null, REGION);
            default -> {
                CreateClusterRequest request = new CreateClusterRequest();
                request.setName("data");
                request.setRoleArn("arn:aws:iam::000000000000:role/other");
                clusters.createCluster(request);
            }
        }
    }

    /** What tells the resource of the name from any other one that had it. */
    private Object stamp(String type) {
        return switch (type) {
            case "SQS::Queue" -> queues.listQueues("data", REGION).getFirst().getCreatedTimestamp();
            case "Kinesis::Stream" -> streams.describeStream("data", REGION).getStreamCreationTimestamp();
            case "Logs::LogGroup" -> logs.describeLogGroups("data", REGION).getFirst().getCreatedTime();
            case "ECR::Repository" ->
                    repositories.describeRepositories(List.of("data"), null, REGION).getFirst().getCreatedAt();
            case "DynamoDB::Table" -> tables.describeTable("data", REGION).getTableId();
            case "OpenSearchService::Domain" -> domains.describeDomain("data", REGION).getCreatedAt();
            default -> clusters.describeCluster("data").getCreatedAt();
        };
    }

    /** Someone deletes the new resource and makes another one of its name. Log groups count in milliseconds. */
    private void replace(String type) {
        delete(type);
        for (long now = System.currentTimeMillis(); now == System.currentTimeMillis();) {
            Thread.onSpinWait();
        }
        make(type);
        other = stamp(type);
    }

    private StackResource create(String type, String properties) {
        JsonNode template = MAPPER.readTree("{" + properties + "}");
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(ACCOUNT, REGION, "my-stack", "stack/id",
                Map.of(), Map.of(), Map.of(), Map.<String, Boolean>of(), Map.<String, JsonNode>of(), MAPPER,
                name -> null);
        return CfnProvisionerFixture.builder().objectMapper(MAPPER).sqs(queues).kinesis(streams).logs(logs)
                .ecr(repositories).dynamoDb(tables).openSearchService(domains).eks(clusters).build().provision("Data",
                        "AWS::" + type, template, engine, REGION, ACCOUNT, "my-stack", null, Map.of(), event -> { },
                        null, null, null, engine);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = CASES)
    void aRefusedSettingTakesOnlyWhatTheStackHasMade(String type, String method, int calls, String properties) {
        for (boolean replaced : new boolean[]{false, true}) {
            this.method = method;
            this.calls = calls;
            refused = true;
            before = replaced ? () -> replace(type) : () -> { };

            StackResource resource = create(type, properties);

            assertEquals("CREATE_FAILED", resource.getStatus());
            assertEquals("refused", resource.getStatusReason());
            if (replaced) {
                assertEquals(other, stamp(type));
            } else {
                assertThrows(RuntimeException.class, () -> stamp(type));
            }
        }
    }

    /** The stack would take that one for its own, and delete it with itself. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = CASES)
    void anotherOneOfTheNameIsNotTheOneThatTheStackHasMade(String type, String method, int calls, String properties) {
        this.method = method;
        this.calls = calls;
        before = () -> replace(type);

        StackResource resource = create(type, properties);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().matches("Resource of type 'AWS::" + type
                + "' with identifier '.*data' was not found."), resource.getStatusReason());
        assertEquals(other, stamp(type));
    }
}
