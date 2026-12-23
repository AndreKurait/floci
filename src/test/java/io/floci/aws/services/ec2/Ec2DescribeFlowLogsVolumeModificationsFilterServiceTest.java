package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.FlowLog;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeModification;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The flow log and volume modification describe filters whose names the service accepts, each answered from what the
 * resource stores: a filter that does not match must leave the resource out, not return every one. The names are those
 * of the Filter.N lists in the API reference of DescribeFlowLogs and DescribeVolumesModifications.
 */
class Ec2DescribeFlowLogsVolumeModificationsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that nothing has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = Ec2ServiceFixtures.mockModeService();
    private final FlowLogService flowLogs = new FlowLogService(service, mock(S3Service.class), new InMemoryStorage<>());

    private FlowLog vpcLog;
    private FlowLog subnetLog;
    private String modifiedVolume;

    @BeforeEach
    void createFixtures() {
        vpcLog = flowLogs.createFlowLog(REGION, "vpc-0aaa", "VPC", "ALL", "s3", "arn:aws:s3:::flow-bucket", null,
                null, null, 600);
        subnetLog = flowLogs.createFlowLog(REGION, "subnet-0bbb", "Subnet", "REJECT", "cloud-watch-logs",
                "arn:aws:logs:us-east-1:000000000000:log-group:flows-b", "flows-b",
                "arn:aws:iam::000000000000:role/flow-logs-role", null, 600);
        service.createTags(REGION, List.of(vpcLog.getFlowLogId()), List.of(new Tag("Name", "vpc-log")));

        Volume volume = service.createVolume(REGION, REGION + "a", "gp3", 8, false, 0, null, null, List.of());
        service.modifyVolume(REGION, volume.getVolumeId(), 16, null, null, null, null, false);
        modifiedVolume = volume.getVolumeId();
    }

    @Test
    void flowLogFiltersAreAnsweredFromWhatTheFlowLogStores() {
        String vpcLogId = vpcLog.getFlowLogId();
        String subnetLogId = subnetLog.getFlowLogId();
        assertEquals(Set.of(vpcLogId), logs("traffic-type", "ALL"));
        assertEquals(Set.of(subnetLogId), logs("traffic-type", "REJECT"));
        assertEquals(Set.of(vpcLogId), logs("resource-id", "vpc-0aaa"));
        assertEquals(Set.of(subnetLogId), logs("resource-id", "subnet-*"));
        assertEquals(Set.of(vpcLogId), logs("log-destination-type", "s3"));
        assertEquals(Set.of(subnetLogId), logs("log-destination-type", "cloud-watch-logs"));
        assertEquals(Set.of(subnetLogId), logs("log-group-name", "flows-b"));
        assertEquals(Set.of(subnetLogId), logs("log-group-name", "*"));
        assertEquals(Set.of(vpcLogId), logs("flow-log-id", vpcLogId));
        assertEquals(Set.of(vpcLogId, subnetLogId), logs("deliver-log-status", "SUCCESS"));
        assertEquals(Set.of(), logs("deliver-log-status", "FAILED"));
        assertEquals(Set.of(vpcLogId), logs("tag-key", "Name"));
        assertEquals(Set.of(vpcLogId), logs("tag:Name", "vpc-log"));
        assertEquals(Set.of(), logs("tag:Name", "other"));
    }

    @Test
    void flowLogFiltersAreJoinedWithAndAndNarrowTheRequestedIds() {
        String vpcLogId = vpcLog.getFlowLogId();
        String subnetLogId = subnetLog.getFlowLogId();
        List<Map.Entry<String, List<String>>> both = List.of(
                new SimpleEntry<>("traffic-type", List.of("ALL")),
                new SimpleEntry<>("resource-id", List.of("subnet-0bbb")));
        assertEquals(Set.of(), ids(flowLogs.describeFlowLogs(REGION, List.of(), both)));
        assertEquals(Set.of(subnetLogId), ids(flowLogs.describeFlowLogs(REGION, List.of(vpcLogId, subnetLogId),
                filter("traffic-type", "REJECT"))));
        assertEquals(Set.of(), ids(flowLogs.describeFlowLogs(REGION, List.of(vpcLogId),
                filter("traffic-type", "REJECT"))));
    }

    @Test
    void aFlowLogFilterWithAValueNothingHasMatchesNoFlowLogWhateverItsName() {
        for (String name : withTagName(FlowLogService.DESCRIBE_FLOW_LOGS_FILTER_NAMES)) {
            assertEquals(Set.of(), logs(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aFlowLogFilterWithoutValuesMatchesNoFlowLogWhateverItsName() {
        for (String name : withTagName(FlowLogService.DESCRIBE_FLOW_LOGS_FILTER_NAMES)) {
            assertEquals(Set.of(), logs(name), name);
        }
    }

    @Test
    void aFlowLogFilterNameAwsDoesNotDocumentIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> logs("not-a-filter", "x"));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void aVolumeModificationFilterWithAValueNothingHasMatchesNoModificationWhateverItsName() {
        assertEquals(Set.of(modifiedVolume), modified("volume-id", modifiedVolume));
        for (String name : Ec2Service.DESCRIBE_VOLUMES_MODIFICATIONS_FILTER_NAMES) {
            assertEquals(Set.of(), modified(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aVolumeModificationFilterWithoutValuesMatchesNoModificationWhateverItsName() {
        for (String name : Ec2Service.DESCRIBE_VOLUMES_MODIFICATIONS_FILTER_NAMES) {
            assertEquals(Set.of(), modified(name), name);
        }
    }

    @Test
    void aVolumeModificationFilterNameAwsDoesNotDocumentIsRefused() {
        for (String name : List.of("not-a-filter", "tag:Name", "tag-key")) {
            AwsException refused = assertThrows(AwsException.class, () -> modified(name, "x"), name);
            assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
            assertEquals(400, refused.getHttpStatus(), name);
        }
    }

    private static Set<String> withTagName(Set<String> names) {
        Set<String> all = new TreeSet<>(names);
        all.add("tag:Name");
        return all;
    }

    private static List<Map.Entry<String, List<String>>> filter(String name, String... values) {
        return List.of(new SimpleEntry<>(name, List.of(values)));
    }

    private Set<String> logs(String name, String... values) {
        return ids(flowLogs.describeFlowLogs(REGION, List.of(), filter(name, values)));
    }

    private static Set<String> ids(List<FlowLog> logs) {
        return logs.stream().map(FlowLog::getFlowLogId).collect(Collectors.toSet());
    }

    private Set<String> modified(String name, String... values) {
        return service.describeVolumesModifications(REGION, List.of(), filter(name, values)).stream()
                .map(VolumeModification::getVolumeId).collect(Collectors.toSet());
    }
}
