package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribeSpotInstanceRequests, DescribeCapacityReservations and DescribeHosts refuse a filter name AWS does not
 * document, answer the documented names from what the resource stores, and match nothing for a filter that carries
 * no value.
 *
 * <p>The three calls let a name they did not evaluate through, so a lookup of a request, a reservation or a host by
 * a misspelled or unsupported name returned every one of them.
 */
@QuarkusTest
class Ec2DescribeSpotCapacityHostsFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";

    private static RequestSpecification form(String action, String... params) {
        RequestSpecification request = given().formParam("Action", action).header("Authorization", AUTH_HEADER);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request;
    }

    private static ValidatableResponse describe(String action, String filterName, String... values) {
        RequestSpecification request = form(action, "Filter.1.Name", filterName);
        for (int i = 0; i < values.length; i++) {
            request = request.formParam("Filter.1.Value." + (i + 1), values[i]);
        }
        return request.when().post("/").then();
    }

    private static String create(String action, String path, String... params) {
        return form(action, params).when().post("/").then().statusCode(200).extract().path(path);
    }

    @Test
    void anUnknownFilterNameIsRefusedByEachCall() {
        for (String action : new String[] {"DescribeSpotInstanceRequests", "DescribeCapacityReservations",
                "DescribeHosts"}) {
            describe(action, "not-a-filter", "anything")
                .statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(containsString("not-a-filter"));
        }
    }

    @Test
    void theSpotRequestFiltersNarrowRatherThanReturningEveryRequest() {
        String action = "DescribeSpotInstanceRequests";
        String path = "RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].";
        ValidatableResponse requested = form("RequestSpotInstances", "SpotPrice", "0.05", "InstanceCount", "1",
                "Type", "one-time", "LaunchSpecification.ImageId", "ami-0abcdef1234567890",
                "LaunchSpecification.InstanceType", "t2.micro", "TagSpecification.1.ResourceType",
                "spot-instances-request", "TagSpecification.1.Tag.1.Key", "FilterProbe",
                "TagSpecification.1.Tag.1.Value", "spot")
            .when().post("/").then().statusCode(200);
        String requestId = requested.extract().path(path + "spotInstanceRequestId");
        String instanceId = requested.extract().path(path + "instanceId");
        try {
            describe(action, "spot-price", "0.05").statusCode(200).body(containsString(requestId));
            describe(action, "spot-price", "9.99").statusCode(200).body(not(containsString(requestId)));
            describe(action, "launch.instance-type", "t2.micro").statusCode(200).body(containsString(requestId));
            describe(action, "launch.instance-type", "m5.24xlarge")
                .statusCode(200).body(not(containsString(requestId)));
            describe(action, "instance-id", instanceId).statusCode(200).body(containsString(requestId));
            describe(action, "tag:FilterProbe", "spot").statusCode(200).body(containsString(requestId));
            describe(action, "tag:FilterProbe", "other").statusCode(200).body(not(containsString(requestId)));
            describe(action, "state").statusCode(200).body(not(containsString(requestId)));
            describe(action, "fault-code", "*").statusCode(200).body(not(containsString(requestId)));
        } finally {
            form("CancelSpotInstanceRequests", "SpotInstanceRequestId.1", requestId)
                .when().post("/").then().statusCode(200);
            form("TerminateInstances", "InstanceId.1", instanceId).when().post("/").then().statusCode(200);
        }
    }

    @Test
    void theCapacityReservationFiltersNarrowRatherThanReturningEveryReservation() {
        String action = "DescribeCapacityReservations";
        String reservationId = create("CreateCapacityReservation",
                "CreateCapacityReservationResponse.capacityReservation.capacityReservationId",
                "InstanceType", "t3.micro", "InstancePlatform", "Linux/UNIX", "AvailabilityZone", "us-east-1a",
                "InstanceCount", "1", "TagSpecification.1.ResourceType", "capacity-reservation",
                "TagSpecification.1.Tag.1.Key", "FilterProbe", "TagSpecification.1.Tag.1.Value", "reservation");
        try {
            describe(action, "instance-type", "t3.micro").statusCode(200).body(containsString(reservationId));
            describe(action, "instance-type", "c5.large").statusCode(200).body(not(containsString(reservationId)));
            describe(action, "instance-match-criteria", "open").statusCode(200).body(containsString(reservationId));
            describe(action, "instance-match-criteria", "targeted")
                .statusCode(200).body(not(containsString(reservationId)));
            describe(action, "owner-id", "999999999999").statusCode(200).body(not(containsString(reservationId)));
            describe(action, "tag:FilterProbe", "reservation").statusCode(200).body(containsString(reservationId));
            describe(action, "tag:FilterProbe", "other").statusCode(200).body(not(containsString(reservationId)));
            describe(action, "state").statusCode(200).body(not(containsString(reservationId)));
            describe(action, "outpost-arn", "*").statusCode(200).body(not(containsString(reservationId)));
        } finally {
            form("CancelCapacityReservation", "CapacityReservationId", reservationId)
                .when().post("/").then().statusCode(200);
        }
    }

    @Test
    void theHostFiltersNarrowRatherThanReturningEveryHost() {
        String action = "DescribeHosts";
        String hostId = create("AllocateHosts", "AllocateHostsResponse.hostIdSet.item",
                "AvailabilityZone", "us-east-1a", "InstanceType", "m5.large", "Quantity", "1",
                "TagSpecification.1.ResourceType", "dedicated-host", "TagSpecification.1.Tag.1.Key", "FilterProbe",
                "TagSpecification.1.Tag.1.Value", "host");
        try {
            describe(action, "availability-zone", "us-east-1a").statusCode(200).body(containsString(hostId));
            describe(action, "availability-zone", "us-east-1b").statusCode(200).body(not(containsString(hostId)));
            describe(action, "instance-type", "m5.large").statusCode(200).body(containsString(hostId));
            describe(action, "instance-type", "c5.large").statusCode(200).body(not(containsString(hostId)));
            describe(action, "tag:FilterProbe", "host").statusCode(200).body(containsString(hostId));
            describe(action, "tag:FilterProbe", "other").statusCode(200).body(not(containsString(hostId)));
            describe(action, "state").statusCode(200).body(not(containsString(hostId)));
            describe(action, "client-token", "*").statusCode(200).body(not(containsString(hostId)));
        } finally {
            form("ReleaseHosts", "HostId.1", hostId).when().post("/").then().statusCode(200);
        }
    }
}
