package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyTarget;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::DBProxyTargetGroup} in isolation, with only {@link RdsService} mocked. */
class RdsDbProxyTargetGroupCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String BEFORE = """
            {"DBProxyName":"one","TargetGroupName":"default","DBClusterIdentifiers":["first"],
             "Tags":[{"Key":"env","Value":"dev"}]}""";

    private final RdsService rds = mock(RdsService.class);
    private final RdsDbProxyTargetGroupCfnProvisioner provisioner = new RdsDbProxyTargetGroupCfnProvisioner(rds);
    private final DbProxyTargetGroup group = group("one");

    @BeforeEach
    void setUp() {
        group.setTargets(List.of(new DbProxyTarget("TRACKED_CLUSTER", "first", "arn:first", "host", 5432)));
        group.setMaxConnectionsPercent(90);
        group.setMaxIdleConnectionsPercent(40);
        group.setConnectionBorrowTimeout(17);
        group.setInitQuery("SET x=1");
        group.setSessionPinningFilters(List.of("EXCLUDE_VARIABLE_SETS"));
        group.setTags(Map.of("env", "dev", "owner", "ops"));
        when(rds.getDbProxyTargetGroupByArn("arn:one", REGION)).thenReturn(group);
        when(rds.describeDbProxyTargetGroups("one", "default", REGION)).thenReturn(List.of(group));
        for (String name : List.of("one", "two")) {
            DbProxy proxy = new DbProxy();
            proxy.setEngineFamily("one".equals(name) ? "POSTGRESQL" : "SQLSERVER");
            when(rds.getDbProxy(name, REGION)).thenReturn(proxy);
            when(rds.reconcileDbProxyTargetGroup(eq(name), eq("default"), any(), any(), anyInt(), anyInt(), anyInt(),
                    any(), any(), eq(REGION))).thenReturn("one".equals(name) ? group : group(name));
        }
    }

    @Test
    void anotherProxyMovesTheResourceToThatProxysGroup() {
        StackResource moved = provision(resource(), BEFORE.replace("\"one\"", "\"two\""), BEFORE);

        assertEquals("arn:two", moved.getPhysicalId());
        assertEquals("two", moved.getAttributes().get("DBProxyName"));
        verify(rds).reconcileDbProxyTargetGroup("two", "default", List.of("first"), List.of(), 10, 5, 120, null,
                List.of(), REGION);
        verify(rds).replaceTags("arn:two", Map.of("env", "dev"), List.of());
        verify(rds, never()).clearDbProxyTargetGroupByArn(any(), any());
    }

    @Test
    void aMoveWhoseTagsAreRefusedEmptiesTheNewGroupAgain() {
        when(rds.replaceTags(eq("arn:two"), any(), any())).thenThrow(new IllegalStateException("no"));
        StackResource resource = resource();

        assertThrows(IllegalStateException.class,
                () -> provision(resource, BEFORE.replace("\"one\"", "\"two\""), BEFORE));

        verify(rds).clearDbProxyTargetGroupByArn("arn:two", REGION);
        assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
    }

    @Test
    void aRollbackPutsBackTheTargetsThePoolAndTheStacksTags() {
        StackResource updated = provision(resource(), """
                {"DBProxyName":"one","TargetGroupName":"default","DBInstanceIdentifiers":["second"],
                 "ConnectionPoolConfigurationInfo":{"MaxConnectionsPercent":50},
                 "Tags":[{"Key":"env","Value":"prod"},{"Key":"new","Value":"1"}]}""", BEFORE);
        verify(rds).reconcileDbProxyTargetGroup("one", "default", List.of(), List.of("second"), 50, 25, 120, null,
                List.of(), REGION);

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).reconcileDbProxyTargetGroup("one", "default", List.of("first"), List.of(), 90, 40, 17, "SET x=1",
                List.of("EXCLUDE_VARIABLE_SETS"), REGION);
        verify(rds).replaceTags("arn:one", Map.of("env", "dev"), List.of("new"));
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"DBProxyName\":\"one\",\"TargetGroupName\":\"other\"}",
            "{\"DBProxyName\":\"one\",\"TargetGroupName\":\"default\","
                    + "\"ConnectionPoolConfigurationInfo\":{\"MaxIdleConnectionsPercent\":1}}",
            "{\"DBProxyName\":\"one\",\"TargetGroupName\":\"default\","
                    + "\"ConnectionPoolConfigurationInfo\":{\"MaxConnectionsPercent\":\"many\"}}"})
    void aTemplateThatCannotBeReadChangesNothing(String properties) {
        clearInvocations(rds);

        assertThrows(AwsException.class, () -> provision(resource(), properties, BEFORE));

        verifyNoInteractions(rds);
    }

    private static DbProxyTargetGroup group(String proxy) {
        DbProxyTargetGroup group = new DbProxyTargetGroup();
        group.setDbProxyName(proxy);
        group.setTargetGroupArn("arn:" + proxy);
        return group;
    }

    private static StackResource resource() {
        StackResource resource = ProvisionContexts.resource("AWS::RDS::DBProxyTargetGroup", "Targets");
        resource.setPhysicalId("arn:one");
        return resource;
    }

    private StackResource provision(StackResource resource, String properties, String before) {
        provisioner.provision(resource, ProvisionContexts.json(properties),
                ProvisionContexts.standalone("arn:one", ProvisionContexts.json(before)));
        return resource;
    }
}
