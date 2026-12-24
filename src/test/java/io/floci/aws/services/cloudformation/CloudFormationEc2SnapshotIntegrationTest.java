package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2BlockPublicAccessService;
import io.floci.aws.services.ec2.Ec2BlockPublicAccessService.Setting;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** EBS snapshots, their block of public access and capacity reservations of a stack, and who may change them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2SnapshotIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final Map<String, String> OLD = Map.of("stage", "old", "dropped", "x");

    @Inject
    Ec2Service ec2;

    @Inject
    Ec2BlockPublicAccessService blockPublicAccess;

    @Test
    void aSnapshotIsTaggedReplacedAndRemovedWithTheStack() {
        deploy("CreateStack", root, snapshot("first", OLD, ""), "CREATE_COMPLETE");
        Snapshot made = snapshot();
        String id = made.getSnapshotId();
        assertEquals("first", made.getDescription());
        assertEquals("completed", made.getState());
        assertEquals(OLD, tags(made.getTags()));
        inAccount(() -> {
            ec2.createTags(REGION, List.of(id), List.of(new Tag("outside", "y")));
            return null;
        });

        deploy("UpdateStack", root, snapshot("first", Map.of("stage", "new"), CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("stage", "old", "dropped", "x", "outside", "y"), tags(snapshot().getTags()));
        deploy("UpdateStack", root, snapshot("first", Map.of("stage", "new"), ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("stage", "new", "outside", "y"), tags(snapshot().getTags()));
        assertEquals(id, snapshot().getSnapshotId());

        deploy("UpdateStack", root, snapshot("second", Map.of("stage", "new"), ""), "UPDATE_COMPLETE");
        assertEquals("second", snapshot().getDescription());
        assertNotEquals(id, snapshot().getSnapshotId());

        deleteStack(root);
        assertEquals(List.of(), snapshots());
    }

    @Test
    void aSnapshotIsTaggedAndDeletedOnlyByWhoMayDoItToThatOne() {
        deploy("CreateStack", root, snapshot("first", OLD, ""), "CREATE_COMPLETE");
        String arn = "arn:aws:ec2:us-east-1::snapshot/" + snapshot().getSnapshotId();
        String volume = allow("ec2:DeleteVolume");
        String wanted = snapshot("first", Map.of("stage", "new"), "");

        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "ec2:*Tags", arn + "0")), wanted,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Tags on resource: " + arn));
        assertEquals(OLD, tags(snapshot().getTags()));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "ec2:*Tags", arn)), wanted, "UPDATE_COMPLETE");

        cfn("DeleteStack", caller(STACKS_ONLY, volume, statement("Allow", "ec2:DeleteSnapshot", arn + "0")))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("ec2:DeleteSnapshot on resource: " + arn));
        assertEquals(1, snapshots().size());
        deleteStack(caller(STACKS_ONLY, volume, statement("Allow", "ec2:DeleteSnapshot", arn)));
    }

    @Test
    void theBlockOfPublicSnapshotsFollowsTheTemplate() {
        inAccount(() -> blockPublicAccess.enable(Setting.SNAPSHOT, REGION, "block-new-sharing"));
        createAs(root, block("Block", "block-all-sharing", CfnStackWaits.failingResourceAfter("Block")), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertBlock("block-new-sharing");
        deleteStack(root);

        deploy("CreateStack", root, block("Block", "block-all-sharing", ""), "CREATE_COMPLETE");
        assertBlock("block-all-sharing");
        deploy("UpdateStack", root, block("Block", "block-new-sharing", CfnStackWaits.failingResourceAfter("Block")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBlock("block-all-sharing");
        deploy("UpdateStack", root, block("Block", "block-new-sharing", ""), "UPDATE_COMPLETE");
        assertBlock("block-new-sharing");

        // The resource removed does not turn off what the one added set.
        deploy("UpdateStack", root, block("Other", "block-all-sharing", ""), "UPDATE_COMPLETE");
        assertBlock("block-all-sharing");

        deleteStack(root);
        assertBlock(Ec2BlockPublicAccessService.UNBLOCKED);
    }

    @Test
    void theBlockOfPublicSnapshotsIsTurnedOffOnlyByWhoMay() {
        assertCreateRefused(caller(STACKS_ONLY), block("Block", "block-all-sharing", ""),
                "ec2:EnableSnapshotBlockPublicAccess", "");
        deleteStack(root);
        deploy("CreateStack", root, block("Block", "block-all-sharing", ""), "CREATE_COMPLETE");

        cfn("DeleteStack", caller(STACKS_ONLY)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertBlock("block-all-sharing");
        deleteStack(caller(STACKS_ONLY, allow("ec2:DisableSnapshotBlockPublicAccess")));
    }

    @Test
    void aCapacityReservationChangesInPlaceAndIsCancelledWithTheStack() {
        String limited = "\"EndDateType\": \"limited\", \"EndDate\": \"2099-01-01T00:00:00Z\","
                + "\"InstanceMatchCriteria\": \"targeted\",";
        deploy("CreateStack", root, reservation("m5.large", 1, limited, OLD, ""), "CREATE_COMPLETE");
        CapacityReservation made = reservations("active").getFirst();
        String id = made.getCapacityReservationId();
        assertReservation(id, 1, "limited", "targeted", OLD);

        String wanted = "\"EndDateType\": \"unlimited\",";
        deploy("UpdateStack", root, reservation("m5.large", 3, wanted, Map.of("stage", "new"),
                CfnStackWaits.failingResourceAfter("It")), "UPDATE_ROLLBACK_COMPLETE");
        assertReservation(id, 1, "limited", "targeted", OLD);
        assertEquals(made.getEndDate(), reservations("active").getFirst().getEndDate());
        deploy("UpdateStack", root, reservation("m5.large", 3, wanted, Map.of("stage", "new"), ""),
                "UPDATE_COMPLETE");
        assertReservation(id, 3, "unlimited", "open", Map.of("stage", "new"));

        deploy("UpdateStack", root, reservation("m5.xlarge", 3, wanted, Map.of("stage", "new"), ""),
                "UPDATE_COMPLETE");
        assertEquals(id, reservations("cancelled").getFirst().getCapacityReservationId());
        assertEquals("m5.xlarge", reservations("active").getFirst().getInstanceType());

        deleteStack(root);
        assertEquals(List.of(), reservations("active"));
    }

    @Test
    void aCapacityReservationIsCancelledOnlyByWhoMayCancelThatOne() {
        deploy("CreateStack", root, reservation("m5.large", 1, "", OLD, ""), "CREATE_COMPLETE");
        String arn = reservations("active").getFirst().getCapacityReservationArn();
        String wanted = reservation("m5.large", 2, "", OLD, "");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "ec2:ModifyCapacityReservation", arn + "0")),
                wanted, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("ec2:ModifyCapacityReservation on resource: " + arn));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "ec2:ModifyCapacityReservation", arn)), wanted,
                "UPDATE_COMPLETE");
        cfn("DeleteStack", caller(STACKS_ONLY, allow("ec2:CreateCapacityReservation"))).when().post("/")
                .then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertEquals(1, reservations("active").size());
        deleteStack(caller(STACKS_ONLY, statement("Allow", "ec2:CancelCapacityReservation", arn)));
    }

    private void assertReservation(String id, int count, String endDateType, String criteria,
                                   Map<String, String> tags) {
        CapacityReservation reservation = reservations("active").getFirst();
        assertEquals(id, reservation.getCapacityReservationId());
        assertEquals(count, reservation.getTotalInstanceCount());
        assertEquals(endDateType, reservation.getEndDateType());
        assertEquals(criteria, reservation.getInstanceMatchCriteria());
        assertEquals(tags, tags(reservation.getTags()));
    }

    private void assertBlock(String state) {
        assertEquals(state, inAccount(() -> blockPublicAccess.getState(Setting.SNAPSHOT, REGION)));
    }

    private Snapshot snapshot() {
        return snapshots().getFirst();
    }

    private List<Snapshot> snapshots() {
        return inAccount(() -> ec2.describeSnapshots(REGION, List.of(), List.of("self"), Map.of()));
    }

    private List<CapacityReservation> reservations(String state) {
        return inAccount(() -> ec2.describeCapacityReservations(REGION, List.of(), Map.of("state", List.of(state))));
    }

    private static Map<String, String> tags(List<Tag> tags) {
        return tags.stream().filter(tag -> !Ec2Service.isAwsTagKey(tag.getKey()))
                .collect(Collectors.toMap(Tag::getKey, Tag::getValue));
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private static String list(Map<String, String> tags) {
        return tags.entrySet().stream()
                .map(tag -> "{\"Key\": \"" + tag.getKey() + "\", \"Value\": \"" + tag.getValue() + "\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String snapshot(String description, Map<String, String> tags, String more) {
        return """
                {"Resources": {
                  "Disk": {"Type": "AWS::EC2::Volume", "Properties": {"AvailabilityZone": "us-east-1a", "Size": 1}},
                  "It": {"Type": "AWS::EC2::Snapshot", "Properties": {"VolumeId": {"Ref": "Disk"},
                    "Description": "%s", "Tags": %s}}%s}}""".formatted(description, list(tags), more);
    }

    private static String block(String logicalId, String state, String more) {
        return """
                {"Resources": {"%s": {"Type": "AWS::EC2::SnapshotBlockPublicAccess",
                  "Properties": {"State": "%s"}}%s}}""".formatted(logicalId, state, more);
    }

    private static String reservation(String type, int count, String settings, Map<String, String> tags,
                                      String more) {
        return """
                {"Resources": {"It": {"Type": "AWS::EC2::CapacityReservation", "Properties": {
                  "InstanceType": "%s", "InstancePlatform": "Linux/UNIX", "AvailabilityZone": "us-east-1a", %s
                  "InstanceCount": %d,
                  "TagSpecifications": [{"ResourceType": "capacity-reservation", "Tags": %s}]}}%s}}"""
                .formatted(type, settings, count, list(tags), more);
    }
}
