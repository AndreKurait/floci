package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The replacement and the rollback of {@code AWS::RDS::DBProxy}, with only {@link RdsService} mocked. */
class RdsDbProxyCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "proxy";
    private static final String OLD_ROLE = "arn:aws:iam::000000000000:role/old";
    private static final String NEW_ROLE = "arn:aws:iam::000000000000:role/new";
    private static final String SECRET = "arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf";
    private static final String BEFORE = """
            {"DBProxyName":"proxy","EngineFamily":"POSTGRESQL","RoleArn":"%s","VpcSubnetIds":["a","b"],
             "Tags":[{"Key":"env","Value":"dev"}]}""".formatted(OLD_ROLE);

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RdsService rds = mock(RdsService.class);
    private final RdsDbProxyCfnProvisioner provisioner = new RdsDbProxyCfnProvisioner(rds);
    private final DbProxy proxy = proxy(NAME);

    @BeforeEach
    void setUp() {
        DbProxyAuth auth = new DbProxyAuth();
        auth.setAuthScheme("SECRETS");
        auth.setSecretArn(SECRET);
        auth.setIamAuth("DISABLED");
        proxy.setRoleArn(OLD_ROLE);
        proxy.setAuth(List.of(auth));
        proxy.setVpcSecurityGroupIds(List.of("sg-1"));
        proxy.setIdleClientTimeout(60);
        proxy.setTags(Map.of("env", "dev", "owner", "ops"));
        when(rds.getDbProxy(NAME, REGION)).thenReturn(proxy);
        when(rds.modifyDbProxy(eq(NAME), any(), any(), any(), any(), any(), any(), any(), any(), eq(REGION)))
                .thenReturn(proxy);
    }

    @Test
    void anotherNameMakesANewProxy() {
        when(rds.createDbProxy(eq("renamed"), any(), anyBoolean(), anyBoolean(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), anyMap(), any(), any(), any())).thenReturn(proxy("renamed"));

        StackResource replaced = provision(BEFORE.replace("\"proxy\"", "\"renamed\""), BEFORE);

        assertEquals("renamed", replaced.getPhysicalId());
        assertEquals("arn:renamed", replaced.getAttributes().get("DBProxyArn"));
        verify(rds, never()).deleteDbProxy(any(), any());
    }

    @Test
    void aReplacementThatIsRefusedLeavesTheProxyAsItWas() {
        when(rds.createDbProxy(eq("renamed"), any(), anyBoolean(), anyBoolean(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), anyMap(), any(), any(), any())).thenThrow(new IllegalStateException("full"));
        StackResource resource = resource(BEFORE);

        assertThrows(IllegalStateException.class,
                () -> provision(resource, BEFORE.replace("\"proxy\"", "\"renamed\""), BEFORE));

        assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        verify(rds, never()).deleteDbProxy(any(), any());
    }

    @Test
    void aRollbackPutsBackEverySettingAndTheStacksTags() {
        StackResource updated = provision("""
                {"DBProxyName":"proxy","EngineFamily":"POSTGRESQL","RoleArn":"%s","VpcSubnetIds":["a","b"],
                 "DefaultAuthScheme":"IAM_AUTH","RequireTLS":false,"DebugLogging":true,"IdleClientTimeout":90,
                 "VpcSecurityGroupIds":["sg-2"],"Tags":[{"Key":"env","Value":"prod"},{"Key":"new","Value":"1"}]}"""
                .formatted(NEW_ROLE), BEFORE);
        verify(rds).modifyDbProxy(NAME, "IAM_AUTH", List.of(), false, 90, true, NEW_ROLE, List.of("sg-2"), null, REGION);
        verify(rds).replaceTags("arn:proxy", Map.of("env", "prod", "new", "1"), List.of());

        assertTrue(provisioner.rollbackUpdate(updated));

        ArgumentCaptor<List<DbProxyAuth>> auth = ArgumentCaptor.captor();
        verify(rds).modifyDbProxy(eq(NAME), eq("NONE"), auth.capture(), eq(true), eq(60), eq(false), eq(OLD_ROLE),
                eq(List.of("sg-1")), isNull(), eq(REGION));
        assertEquals((JsonNode) mapper.valueToTree(proxy.getAuth()), mapper.valueToTree(auth.getValue()));
        verify(rds).replaceTags("arn:proxy", Map.of("env", "dev"), List.of("new"));
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateWhoseTagsAreRefusedPutsTheSettingsBack() {
        when(rds.replaceTags(anyString(), eq(Map.of("env", "prod")), any())).thenThrow(new IllegalStateException("no"));

        assertThrows(IllegalStateException.class, () -> provision(BEFORE.replace("dev", "prod"), BEFORE));

        verify(rds).modifyDbProxy(eq(NAME), eq("NONE"), any(), eq(true), eq(60), eq(false), eq(OLD_ROLE),
                eq(List.of("sg-1")), isNull(), eq(REGION));
    }

    private static DbProxy proxy(String name) {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName(name);
        proxy.setDbProxyArn("arn:" + name);
        return proxy;
    }

    private static StackResource resource(String before) {
        StackResource resource = ProvisionContexts.resource("AWS::RDS::DBProxy", "Proxy");
        resource.setPhysicalId(before == null ? null : NAME);
        return resource;
    }

    private StackResource provision(String properties, String before) {
        return provision(resource(before), properties, before);
    }

    private StackResource provision(StackResource resource, String properties, String before) {
        provisioner.provision(resource, ProvisionContexts.json(properties), ProvisionContexts.standalone(
                resource.getPhysicalId(), before == null ? null : ProvisionContexts.json(before)));
        return resource;
    }
}
