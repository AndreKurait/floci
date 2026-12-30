package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CapacityReservation;
import software.amazon.awssdk.services.ec2.model.CustomerGateway;
import software.amazon.awssdk.services.ec2.model.Host;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack's customer gateway, Dedicated Host and Capacity Reservation, as EC2 reports them. */
@QuarkusTest
class Ec2TaggedResourceCfnIntegrationTest {

    private static final List<String> RESERVATION_ATTRIBUTES = List.of("Id", "CapacityReservationArn", "OwnerId",
            "State", "TotalInstanceCount", "AvailableInstanceCount", "StartDate", "CreateDate", "ReservationType");
    private static final List<String> REFS = List.of("Gateway", "Host", "Reservation");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ec2-tagged");

    @Test
    void allThreeFollowTheStack() {
        Ec2Client ec2 = stack.client(Ec2Client.builder());
        Stack created = stack.create(template("one", "before", 1, ""));
        assertHeld(ec2, created, "one", "before", 1);

        stack.update(template("two", "after", 2, CfnStackWaits.failingResourceAfter("Reservation")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHeld(ec2, created, "one", "before", 1);

        Stack updated = stack.update(template("one", "after", 2, ""), "UPDATE_COMPLETE");
        assertEquals(refs(created), refs(updated));
        assertHeld(ec2, updated, "one", "after", 2);

        Stack replaced = stack.update(template("two", "after", 2, ""), "UPDATE_COMPLETE");
        assertTrue(refs(updated).stream().noneMatch(refs(replaced)::contains), () -> refs(replaced).toString());
        assertHeld(ec2, replaced, "two", "after", 2);
        assertGone(ec2, updated);

        CfnStackWaits.deleteStack(stack.name());
        assertGone(ec2, replaced);
    }

    private static List<String> refs(Stack current) {
        return REFS.stream().map(name -> output(current, name)).toList();
    }

    private static void assertHeld(Ec2Client ec2, Stack current, String name, String stage, int count) {
        CustomerGateway gateway = gateway(ec2, output(current, "Gateway"));
        assertEquals(output(current, "Gateway"), output(current, "GatewayId"));
        assertEquals(List.of("available", "ipsec.1", "198.51.100.7", "65010", name, List.of(stage)),
                List.of(gateway.state(), gateway.type(), gateway.ipAddress(), gateway.bgpAsn(), gateway.deviceName(),
                        stages(gateway.tags())));

        Host host = host(ec2, output(current, "Host"));
        assertEquals(output(current, "Host"), output(current, "HostId"));
        assertEquals(List.of("available", "m5", name, count == 1 ? "off" : "on", List.of(stage)),
                List.of(host.stateAsString(), host.hostProperties().instanceFamily(), host.assetId(),
                        host.hostRecoveryAsString(), stages(host.tags())));

        CapacityReservation reservation = reservation(ec2, output(current, "Reservation"));
        assertEquals(List.of("t3.micro", "Linux/UNIX", name, List.of(stage)),
                List.of(reservation.instanceType(), reservation.instancePlatformAsString(),
                        reservation.placementGroupArn(), stages(reservation.tags())));
        assertEquals(List.of(reservation.capacityReservationId(), reservation.capacityReservationArn(),
                        reservation.ownerId(), "active", String.valueOf(count), String.valueOf(count),
                        reservation.startDate().toString(), reservation.createDate().toString(),
                        "default"),
                RESERVATION_ATTRIBUTES.stream().map(attribute -> output(current, attribute)).toList());
    }

    private static List<String> stages(List<Tag> tags) {
        return tags.stream().filter(tag -> "stage".equals(tag.key())).map(Tag::value).toList();
    }

    private static CustomerGateway gateway(Ec2Client ec2, String id) {
        return ec2.describeCustomerGateways(request -> request.customerGatewayIds(id)).customerGateways().getFirst();
    }

    private static Host host(Ec2Client ec2, String id) {
        return ec2.describeHosts(request -> request.hostIds(id)).hosts().getFirst();
    }

    private static CapacityReservation reservation(Ec2Client ec2, String id) {
        return ec2.describeCapacityReservations(request -> request.capacityReservationIds(id))
                .capacityReservations().getFirst();
    }

    private static void assertGone(Ec2Client ec2, Stack former) {
        assertEquals(List.of("deleted", "released", "cancelled"),
                List.of(gateway(ec2, output(former, "Gateway")).state(),
                        host(ec2, output(former, "Host")).stateAsString(),
                        reservation(ec2, output(former, "Reservation")).stateAsString()));
    }

    private static String template(String name, String stage, int count, String more) {
        StringBuilder attributes = new StringBuilder();
        for (String attribute : RESERVATION_ATTRIBUTES) {
            attributes.append(", \"%1$s\": {\"Value\": {\"Fn::GetAtt\": [\"Reservation\", \"%1$s\"]}}"
                    .formatted(attribute));
        }
        return """
                {"Resources": {
                   "Gateway": {"Type": "AWS::EC2::CustomerGateway", "Properties": {
                     "Type": "ipsec.1", "IpAddress": "198.51.100.7", "BgpAsn": 65010, "DeviceName": "%1$s",
                     "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                   "Host": {"Type": "AWS::EC2::Host", "DependsOn": "Gateway", "Properties": {
                     "AvailabilityZone": "us-east-1a", "InstanceFamily": "m5", "AssetId": "%1$s",
                     "HostRecovery": "%4$s", "Tags": [{"Key": "stage", "Value": "%2$s"}]}},
                   "Reservation": {"Type": "AWS::EC2::CapacityReservation", "DependsOn": "Host", "Properties": {
                     "AvailabilityZone": "us-east-1a", "InstanceType": "t3.micro", "InstancePlatform": "Linux/UNIX",
                     "InstanceCount": %3$d, "PlacementGroupArn": "%1$s", "TagSpecifications": [{
                       "ResourceType": "capacity-reservation", "Tags": [{"Key": "stage", "Value": "%2$s"}]}]}}%5$s},
                 "Outputs": {
                   "Gateway": {"Value": {"Ref": "Gateway"}}, "Host": {"Value": {"Ref": "Host"}},
                   "GatewayId": {"Value": {"Fn::GetAtt": ["Gateway", "CustomerGatewayId"]}},
                   "HostId": {"Value": {"Fn::GetAtt": ["Host", "HostId"]}},
                   "Reservation": {"Value": {"Ref": "Reservation"}}%6$s}}"""
                .formatted(name, stage, count, count == 1 ? "off" : "on", more, attributes);
    }
}
