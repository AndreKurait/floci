package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceAttachment;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2NetworkInterfaceAttachmentFilterIntegrationTest {

    private static final DateTimeFormatter ATTACH_TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    @Test
    void attachmentFiltersMatchOnlyInterfacesWithTheRequestedAttribute() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002113", Region.US_EAST_1)) {
            Instance instance = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                    .instanceType("t2.micro").minCount(1).maxCount(1)).instances().getFirst();
            try {
                String attached = instance.networkInterfaces().getFirst().networkInterfaceId();
                String available = ec2.createNetworkInterface(request -> request.subnetId(instance.subnetId()))
                        .networkInterface().networkInterfaceId();
                try {
                    Filter ids = Filter.builder().name("network-interface-id").values(attached, available).build();
                    NetworkInterfaceAttachment attachment = ec2.describeNetworkInterfaces(request -> request
                            .networkInterfaceIds(attached)).networkInterfaces().getFirst().attachment();
                    assertAttribute(ec2, ids, attached, "attachment.attachment-id", attachment.attachmentId(),
                            "eni-attach-00000000000000000");
                    assertAttribute(ec2, ids, attached, "attachment.attach-time",
                            ATTACH_TIME.format(attachment.attachTime()), "1970-01-01T00:00:00.000Z");
                    assertAttribute(ec2, ids, attached, "attachment.device-index", "0", "1");
                    assertAttribute(ec2, ids, attached, "attachment.delete-on-termination", "true", "false");
                    assertAttribute(ec2, ids, attached, "attachment.instance-owner-id", "100000002113", "100000002114");
                    assertAttribute(ec2, ids, attached, "attachment.status", "attached", "detaching");
                    assertEquals(List.of(attached), matchingIds(ec2, ids, "attachment.status", "attaching", "attached"));
                } finally {
                    ec2.deleteNetworkInterface(request -> request.networkInterfaceId(available));
                }
            } finally {
                ec2.terminateInstances(request -> request.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aZoneWithoutInterfacesHasNone() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002113", Region.US_EAST_1)) {
            String subnet = ec2.describeSubnets().subnets().getFirst().subnetId();
            String id = ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                    .networkInterfaceId();
            try {
                assertEquals(List.of(), ec2.describeNetworkInterfaces(request -> request.filters(
                        filter -> filter.name("availability-zone").values("us-east-1z"))).networkInterfaces());
            } finally {
                ec2.deleteNetworkInterface(request -> request.networkInterfaceId(id));
            }
        }
    }

    /**
     * As <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/wire/ec2/ec2mr-pip-describe-network-interfaces-maxresults-floor-and-filter-name-precedence-rejected.json">AWS's
     * evaluation suite</a> records it.
     */
    @Test
    void anUnknownNameIsRefusedAfterAMaxResultsOutOfRange() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "100000002113", Region.US_EAST_1)) {
            Filter unknown = Filter.builder().name("bogus-filter-name").values("x").build();
            assertAwsError("InvalidParameterValue", 400, "The filter 'bogus-filter-name' is invalid",
                    () -> ec2.describeNetworkInterfaces(request -> request.filters(unknown)));
            Ec2Exception range = assertThrows(Ec2Exception.class,
                    () -> ec2.describeNetworkInterfaces(request -> request.filters(unknown).maxResults(1)));
            assertTrue(range.awsErrorDetails().errorMessage().contains("MaxResults"), range.getMessage());
        }
    }

    private static void assertAttribute(Ec2Client ec2, Filter ids, String attached, String name,
                                        String matchingValue, String otherValue) {
        assertEquals(List.of(attached), matchingIds(ec2, ids, name, matchingValue), name);
        assertEquals(List.of(), matchingIds(ec2, ids, name, otherValue), name);
    }

    private static List<String> matchingIds(Ec2Client ec2, Filter ids, String name, String... values) {
        Filter attribute = Filter.builder().name(name).values(values).build();
        return ec2.describeNetworkInterfaces(request -> request.filters(ids, attribute)).networkInterfaces()
                .stream().map(NetworkInterface::networkInterfaceId).toList();
    }
}
