package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessEndpoints;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.WorkgroupSettings;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** A new data warehouse that the stack cannot finish goes again, but never another one that has its name by then. */
class RedshiftCfnFailedCreateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** A type, the method that a part of its template goes to, the answer when that one has gone, the template. */
    private static final String CASES = """
            Redshift::Cluster | modifyCluster | Cluster db1 not found | \
            "ClusterIdentifier":"db1","NodeType":"ra3.large","SnapshotIdentifier":"snap","VpcSecurityGroupIds":["sg-1"]
            Redshift::Cluster | createTags | Cluster db1 not found | \
            "ClusterIdentifier":"db1","NodeType":"ra3.large","MasterUsername":"admin","MasterUserPassword":"Password1",\
            "Tags":[{"Key":"env","Value":"test"}]
            RedshiftServerless::Namespace | requireCreated | The namespace db1 was not found. | "NamespaceName":"db1"
            RedshiftServerless::Workgroup | restoreCreated | The workgroup db1 was not found. | \
            "WorkgroupName":"db1","NamespaceName":"data","SnapshotName":"snap"
            """;
    private RedshiftService clusters;
    private RedshiftServerlessService serverless;
    /** The method at which another client does something, and whether it is refused then. */
    private String method;
    private Runnable before;
    private boolean refused;
    private Object other;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().redshift().proxyBasePort()).thenReturn(7100);
        when(config.services().redshift().proxyMaxPort()).thenReturn(7199);
        when(config.services().redshift().endpointHost()).thenReturn(Optional.empty());
        when(config.storage().persistentPath()).thenReturn(System.getProperty("java.io.tmpdir"));
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        RedshiftContainerManager containers = mock(RedshiftContainerManager.class);
        when(containers.start(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("id", "container", "backend", 5432));
        clusters = watched(RedshiftService.class, new RedshiftService(new InMemoryStorageFactory(ACCOUNT), containers,
                config, regions, mock(RedshiftProxyManager.class), mock(DockerHostResolver.class),
                new RedshiftCredentialBroker(), null, MAPPER, null, null, null, null, null, null, null,
                allowServiceCalls()));
        RedshiftServerlessEndpoints endpoints = mock(RedshiftServerlessEndpoints.class);
        when(endpoints.allocate()).thenReturn(new Endpoint("localhost", 7100));
        RedshiftServerlessRuntime runtime = mock(RedshiftServerlessRuntime.class);
        when(runtime.start(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any()))
                .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 5432));
        serverless = watched(RedshiftServerlessService.class, new RedshiftServerlessService(
                new InMemoryStorageFactory(ACCOUNT), regions, endpoints, runtime, config));
        clusters.createCluster("source", "ra3.large", "admin", "Password1", null, List.of());
        clusters.createSnapshot("snap", "source");
        createNamespace("data");
    }

    private <T> T watched(Class<T> type, T service) {
        return mock(type, withSettings().spiedInstance(service).defaultAnswer(this::answer));
    }

    private Object answer(InvocationOnMock call) throws Throwable {
        if (call.getMethod().getName().equals(method)) {
            method = null;
            before.run();
            if (refused) {
                throw new AwsException("ValidationException", "refused", 400);
            }
        }
        return call.callRealMethod();
    }

    /** Someone deletes the new resource. */
    private void delete(String type) {
        switch (type) {
            case "Redshift::Cluster" -> clusters.deleteCluster("db1");
            case "RedshiftServerless::Namespace" -> serverless.deleteNamespace("db1", REGION);
            default -> serverless.deleteWorkgroup("db1", REGION);
        }
    }

    /** Someone deletes the new resource and makes another one of its name. */
    private void replace(String type) {
        delete(type);
        switch (type) {
            case "Redshift::Cluster" ->
                    clusters.createCluster("db1", "ra3.large", "other", "Password1", null, List.of());
            case "RedshiftServerless::Namespace" -> createNamespace("db1");
            default -> serverless.createWorkgroup("db1", "data", new WorkgroupSettings(null, null, null, null, null,
                    null, null, null, null, null, null, null), Map.of(), REGION);
        }
        other = named(type);
    }

    private void createNamespace(String name) {
        serverless.createNamespace(name, "admin", "dev", null, null, List.of(), List.of(), Map.of(), REGION);
    }

    private Object named(String type) {
        return switch (type) {
            case "Redshift::Cluster" -> clusters.describeClusters("db1").getFirst();
            case "RedshiftServerless::Namespace" -> serverless.getNamespace("db1", REGION);
            default -> serverless.getWorkgroup("db1", REGION);
        };
    }

    private StackResource create(String type, String properties) {
        JsonNode template = MAPPER.readTree("{" + properties + "}");
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(ACCOUNT, REGION, "my-stack", "stack/id",
                Map.of(), Map.of(), Map.of(), Map.<String, Boolean>of(), Map.<String, JsonNode>of(), MAPPER,
                name -> null);
        return CfnProvisionerFixture.builder().objectMapper(MAPPER).redshift(clusters)
                .redshiftServerlessService(serverless).build().provision("Db", "AWS::" + type, template, engine,
                        REGION, ACCOUNT, "my-stack", null, Map.of(), event -> { }, null, null, null, engine);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = CASES)
    void aRefusedSettingTakesOnlyWhatTheStackHasMade(String type, String method, String notFound, String properties) {
        for (boolean replaced : new boolean[]{false, true}) {
            this.method = method;
            refused = true;
            before = replaced ? () -> replace(type) : () -> { };

            StackResource resource = create(type, properties);

            assertEquals("CREATE_FAILED", resource.getStatus());
            assertEquals("refused", resource.getStatusReason());
            if (replaced) {
                assertSame(other, named(type));
            } else {
                assertThrows(AwsException.class, () -> named(type));
            }
        }
    }

    /** What the template asks for next would go to the other one, and the stack would take that for its own. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = CASES)
    void anotherOneOfTheNameIsNotTheOneThatTheStackHasMade(String type, String method, String notFound,
                                                           String properties) {
        this.method = method;
        before = () -> replace(type);

        StackResource resource = create(type, properties);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals(notFound, resource.getStatusReason());
        assertSame(other, named(type));
        delete(type);

        this.method = method;
        before = () -> delete(type);
        assertEquals("CREATE_FAILED", create(type, properties).getStatus());
        assertThrows(AwsException.class, () -> named(type));
    }
}
