package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.ScheduledAction;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftSnapshotCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RedshiftScheduledActionService actions = mock(RedshiftScheduledActionService.class);
    private final CfnResourceAccess access = CfnResourceAccesses.enforcing("""
            {"Statement": [{"Effect": "Allow", "Resource": "*", "Action": "*"}, {"Effect": "Deny",
            "Action": "redshift:PauseCluster", "Resource": "arn:aws:redshift:*:*:cluster:prod"}]}""");
    private final CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
            new CloudFormationResourceRegistry(List.of(new RedshiftSnapshotCfnProvisioner(mock(RedshiftService.class),
                    actions, access))), mock(CfnDynamicReferences.class), null, access);

    /** A scheduled action needs the right to the operation it runs, on its cluster, where the stack sets either. */
    @ParameterizedTest
    @CsvSource({"PauseCluster, prod, , , false", "PauseCluster, dev, , , true", "ResumeCluster, prod, , , true",
            "PauseCluster, prod, PauseCluster, prod, true", "PauseCluster, prod, PauseCluster, dev, false",
            "PauseCluster, prod, ResumeCluster, prod, false"})
    void aScheduledActionIsCheckedOnTheOperationItRuns(String type, String cluster, String heldType,
                                                       String heldCluster, boolean allowed) {
        when(actions.getScheduledAction(anyString())).thenReturn(action(heldType, heldCluster));

        StackResource made = provision(type, cluster, heldType, heldCluster);

        assertEquals(allowed ? "CREATE_COMPLETE" : "CREATE_FAILED", made.getStatus(), made.getStatusReason());
        if (!allowed) {
            assertTrue(made.getStatusReason().contains("is not authorized to perform: redshift:PauseCluster on "
                    + "resource: arn:aws:redshift:us-east-1:000000000000:cluster:prod"), made.getStatusReason());
        }
    }

    /** A rollback that gives the action its former operation needs the right to it as an update does. */
    @ParameterizedTest
    @CsvSource({"PauseCluster, false", "ResumeCluster, true"})
    void aRollbackIsCheckedOnTheOperationItGivesBack(String heldType, boolean allowed) {
        when(actions.getScheduledAction(anyString())).thenReturn(action(heldType, "prod"));
        StackResource changed = provision("PauseCluster", "dev", heldType, "prod");
        when(actions.getScheduledAction(anyString())).thenReturn(action("PauseCluster", "dev"));

        if (allowed) {
            assertTrue(dispatcher.rollbackUpdate(changed));
        } else {
            assertThrows(AwsException.class, () -> dispatcher.rollbackUpdate(changed));
        }
        verify(actions, times(allowed ? 1 : 0)).restoreScheduledAction(any());
    }

    private StackResource provision(String type, String cluster, String heldType, String heldCluster) {
        return dispatcher.provision("Nightly", "AWS::Redshift::ScheduledAction", properties(type, cluster),
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "test-stack", MAPPER,
                        value -> value), "us-east-1", "000000000000", "test-stack",
                heldType == null ? null : "nightly", Map.of(), event -> { },
                heldType == null ? null : properties(heldType, heldCluster), null, null, null, null, null, null);
    }

    private static ScheduledAction action(String type, String cluster) {
        ScheduledAction action = new ScheduledAction();
        action.setScheduledActionName("nightly");
        action.setTargetActionType(type);
        action.setClusterIdentifier(cluster);
        return action;
    }

    private static JsonNode properties(String type, String cluster) {
        return MAPPER.readTree("""
                {"ScheduledActionName": "nightly", "Schedule": "cron(0 1 * * ? *)",
                "TargetAction": {"%s": {"ClusterIdentifier": "%s"}}}""".formatted(type, cluster));
    }
}
