package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbRoleAssociation;
import io.floci.aws.services.ssm.SsmService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The roles a stack gives a DB instance or a DB proxy are checked before RDS is asked for anything. */
class RdsRolePassCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String OLD = "arn:aws:iam::000000000000:role/old";
    private static final String NEW = "arn:aws:iam::000000000000:role/new";
    private static final String PROXY = """
            {"DBProxyName":"proxy","EngineFamily":"POSTGRESQL","DefaultAuthScheme":"IAM_AUTH",
             "RoleArn":"%s","VpcSubnetIds":["a","b"]}""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final DbInstance instance = new DbInstance();
    private final RdsService rds = mock(RdsService.class, call -> switch (call.getMethod().getName()) {
        case "createDbInstance", "modifyDbInstance", "addRoleToDbInstance" -> instance();
        default -> Mockito.RETURNS_DEFAULTS.answer(call);
    });
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private CfnResourceDispatcher provisioner;

    private DbInstance instance() {
        return instance;
    }

    @BeforeEach
    void setUp() {
        instance.setDbInstanceIdentifier("db");
        when(rds.getDbInstance("db", REGION)).thenReturn(instance);
        when(rds.instanceCertificate(any())).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-rsa2048-g1", Instant.parse("2061-05-25T23:34:57Z")));
        provisioner = CfnProvisionerFixture.builder().ssm(mock(SsmService.class)).objectMapper(mapper)
                .rds(rds, operationCaller).build();
    }

    @Test
    void aNewInstanceIsNotCreatedWithARoleThatMayNotBePassed() {
        refuse("rds:AddRoleToDBInstance", NEW);

        StackResource refused = provision("AWS::RDS::DBInstance", roles(OLD, NEW), null, null);

        assertEquals("CREATE_FAILED", refused.getStatus());
        verify(operationCaller).requireMayPassRoles("rds:AddRoleToDBInstance", Map.of("RoleArn", OLD), REGION);
        assertEquals(0, calls("createDbInstance"));
    }

    @Test
    void anUpdateChecksTheRolesTheInstanceDoesNotHaveYetBeforeItChangesAnything() {
        instance.setAssociatedRoles(List.of(new DbRoleAssociation(OLD, "s3Import")));
        provision("AWS::RDS::DBInstance", roles(OLD), "db", roles(OLD));
        verify(operationCaller, never()).requireMayPassRoles(anyString(), anyMap(), anyString());
        Mockito.clearInvocations(rds);
        refuse("rds:AddRoleToDBInstance", NEW);

        StackResource refused = provision("AWS::RDS::DBInstance", roles(OLD, NEW), "db", roles(OLD));

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals(0, calls("modifyDbInstance"));
    }

    @Test
    void aProxyIsNeitherCreatedNorMovedToARoleThatMayNotBePassed() {
        refuse("rds:CreateDBProxy", NEW);
        assertEquals("CREATE_FAILED", provision("AWS::RDS::DBProxy", PROXY.formatted(NEW), null, null).getStatus());
        assertEquals(0, calls("createDbProxy"));

        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("proxy");
        proxy.setEngineFamily("POSTGRESQL");
        proxy.setVpcSubnetIds(List.of("a", "b"));
        proxy.setRoleArn(OLD);
        when(rds.getDbProxy("proxy", REGION)).thenReturn(proxy);
        refuse("rds:ModifyDBProxy", NEW);
        assertEquals("CREATE_FAILED", provision("AWS::RDS::DBProxy", PROXY.formatted(NEW), "proxy",
                PROXY.formatted(OLD)).getStatus());
        assertEquals(0, calls("modifyDbProxy"));

        provision("AWS::RDS::DBProxy", PROXY.formatted(OLD), "proxy", PROXY.formatted(OLD));
        verify(operationCaller, never()).requireMayPassRoles("rds:ModifyDBProxy", Map.of("RoleArn", OLD), REGION);
        assertEquals(1, calls("modifyDbProxy"));
    }

    private void refuse(String operation, String role) {
        doThrow(new AwsException("AccessDenied", "not authorized", 403))
                .when(operationCaller).requireMayPassRoles(operation, Map.of("RoleArn", role), REGION);
    }

    private long calls(String method) {
        return Mockito.mockingDetails(rds).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals(method)).count();
    }

    private static String roles(String... arns) {
        StringBuilder roles = new StringBuilder();
        for (String arn : arns) {
            roles.append(roles.isEmpty() ? "" : ",").append("{\"FeatureName\":\"s3Import\",\"RoleArn\":\"")
                    .append(arn).append("\"}");
        }
        return "{\"DBInstanceIdentifier\":\"db\",\"Engine\":\"postgres\",\"AssociatedRoles\":[" + roles + "]}";
    }

    private StackResource provision(String type, String json, String physicalId, String before) {
        return provisioner.provision("Resource", type, mapper.readTree(json), engine(), REGION, "000000000000",
                "my-stack", physicalId, Map.of(), event -> { }, before == null ? null : mapper.readTree(before), null,
                null, engine());
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine("000000000000", REGION, "my-stack", "stack/id", Map.of(), Map.of(),
                Map.of(), Map.<String, Boolean>of(), Map.<String, JsonNode>of(), mapper, name -> null);
    }
}
