package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** A new database that the stack cannot finish goes again, but never another one that has its name by then. */
class RdsCfnFailedCreateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private RdsService rds;
    /** The method before or after which another client does something, and whether it is refused then. */
    private String method;
    private Runnable before;
    private Runnable after;
    private boolean refused;
    private Object other;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().rds().proxyBasePort()).thenReturn(7000);
        when(config.services().rds().proxyMaxPort()).thenReturn(7099);
        when(config.services().rds().mock()).thenReturn(true);
        Ec2Service ec2 = mock(Ec2Service.class);
        when(ec2.resolveDefaultVpcId(any())).thenReturn("vpc-default");
        when(ec2.describeSubnets(any(), anyList(), any())).thenAnswer(call -> Stream.of("a", "b").map(zone -> {
            Subnet subnet = new Subnet();
            subnet.setSubnetId("subnet-" + zone);
            subnet.setVpcId("vpc-default");
            subnet.setAvailabilityZone(call.getArgument(0) + zone);
            return subnet;
        }).toList());
        RdsService service = new RdsService(mock(RdsContainerManager.class), mock(RdsProxyManager.class), ec2,
                new RegionResolver(REGION, ACCOUNT), config, new InMemoryStorageFactory(ACCOUNT), null, null, null,
                null, null, null);
        rds = mock(RdsService.class, withSettings().spiedInstance(service).defaultAnswer(this::answer));
        rds.createDbInstance("source", "postgres", "16.3", "admin", "password", "app", "db.t3.medium", 20, false, null,
                null, null);
        rds.createDbSnapshot("snap", "source");
        rds.createDbCluster("source", "aurora-postgresql", "16.3", "admin", "password", "app", false, null);
        rds.createDbClusterSnapshot("snap", "source", Map.of());
    }

    private Object answer(InvocationOnMock call) throws Throwable {
        if (call.getMethod().getName().equals(method)) {
            method = null;
            if (before == null) {
                Object made = call.callRealMethod();
                after.run();
                return made;
            }
            before.run();
            if (refused) {
                throw new AwsException("InvalidParameterValue", "refused", 400);
            }
        }
        return call.callRealMethod();
    }

    /** Someone deletes the new database and makes another one of its name. */
    private void replace(String type) {
        if (type.equals("DBCluster")) {
            rds.setDeletionProtection(REGION, "db", false);
            rds.deleteDbCluster("db", REGION);
            rds.createDbCluster("db", "aurora-postgresql", "16.3", "other", "password-of-another", "app", false, null);
        } else {
            rds.deleteDbInstance("db", REGION);
            rds.createDbInstance("db", "postgres", "16.3", "other", "password-of-another", "app", "db.t3.medium", 20,
                    false, null, null, null);
        }
        other = named(type);
    }

    private StackResource create(String type, String properties) {
        JsonNode template = MAPPER.readTree("""
                {"%sIdentifier":"db","Engine":"%s","MasterUsername":"admin","MasterUserPassword":"password",%s}
                """.formatted(type, type.equals("DBCluster") ? "aurora-postgresql" : "postgres", properties));
        CloudFormationTemplateEngine engine = new CloudFormationTemplateEngine(ACCOUNT, REGION, "my-stack", "stack/id",
                Map.of(), Map.of(), Map.of(), Map.<String, Boolean>of(), Map.<String, JsonNode>of(), MAPPER,
                name -> null);
        return CfnProvisionerFixture.builder().objectMapper(MAPPER).rds(rds).build().provision("Db",
                "AWS::RDS::" + type, template, engine, REGION, ACCOUNT, "my-stack", null, Map.of(), event -> { },
                null, null, null, engine);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DBInstance | modifyDbInstance | "DBSnapshotIdentifier":"snap"
            DBInstance | addRoleToDbInstance | "AssociatedRoles":[{"RoleArn":"%s","FeatureName":"s3Import"}]
            DBInstance | startDbInstanceAutomatedBackupsReplication | "AutomaticBackupReplicationRegion":"us-west-2"
            DBCluster | modifyDbCluster | "SnapshotIdentifier":"snap"
            DBCluster | setDbClusterRequestSettings | "DeletionProtection":true
            """)
    void aRefusedSettingTakesOnlyTheDatabaseThatTheStackHasMade(String type, String method, String properties) {
        for (boolean replaced : new boolean[]{false, true}) {
            this.method = method;
            refused = true;
            before = replaced ? () -> replace(type) : () -> { };

            StackResource resource = create(type, properties.replace("%s", "arn:aws:iam::000000000000:role/a"));

            assertEquals("CREATE_FAILED", resource.getStatus());
            assertEquals("refused", resource.getStatusReason());
            if (replaced) {
                assertSame(other, named(type));
            } else {
                assertThrows(AwsException.class, () -> named(type));
            }
        }
    }

    /** The settings of the template that follow would go to the other one, and the stack would take it for its own. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DBInstance | modifyDbInstance | "DBSnapshotIdentifier":"snap"
            DBInstance | setInstancePromotionTier | "PromotionTier":3
            DBInstance | setInstanceNetworkType | "NetworkType":"IPV4"
            DBInstance | addRoleToDbInstance | "AssociatedRoles":[{"RoleArn":"%s","FeatureName":"s3Import"}]
            DBInstance | startDbInstanceAutomatedBackupsReplication | "AutomaticBackupReplicationRegion":"us-west-2"
            DBCluster | modifyDbCluster | "SnapshotIdentifier":"snap"
            DBCluster | setDbClusterRequestSettings | "DeletionProtection":true
            """)
    void anotherDatabaseOfTheNameIsNotTheOneThatTheStackHasMade(String type, String method, String properties) {
        this.method = method;
        before = () -> replace(type);

        StackResource resource = create(type, properties.replace("%s", "arn:aws:iam::000000000000:role/a"));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals(type.replace("DB", "DB ").toLowerCase(Locale.ROOT).replace("db", "DB") + " db not found.",
                resource.getStatusReason());
        assertSame(other, named(type));
    }

    @ParameterizedTest
    @CsvSource({"DBInstance, restoreDbInstanceFromDbSnapshot, DBSnapshotIdentifier",
            "DBCluster, restoreDbClusterFromSnapshot, SnapshotIdentifier"})
    void thePasswordOfTheTemplateGoesToNoOtherDatabaseOfTheName(String type, String method, String source) {
        this.method = method;
        after = () -> replace(type);

        assertEquals("CREATE_FAILED", create(type, "\"" + source + "\":\"snap\"").getStatus());

        assertSame(other, named(type));
        assertEquals("password-of-another", other instanceof DbCluster cluster ? cluster.getMasterPassword()
                : ((DbInstance) other).getMasterPassword());
    }

    private Object named(String type) {
        return type.equals("DBCluster") ? rds.getDbCluster("db", REGION) : rds.getDbInstance("db", REGION);
    }
}
