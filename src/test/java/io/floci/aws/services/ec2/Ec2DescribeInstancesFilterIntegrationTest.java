package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceLifecycleType;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.RequestSpotInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ec2.model.RunInstancesResponse;
import software.amazon.awssdk.services.ec2.model.SpotInstanceRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * DescribeInstances keeps the instances that have the value of a filter and drops the others, for the filters
 * the service accepted and did not evaluate.
 */
@QuarkusTest
class Ec2DescribeInstancesFilterIntegrationTest {

    private static final String NO_SUCH_VALUE = "floci-test-no-such-value";

    @Test
    void filtersForValuesTheInstanceHasKeepItAndOtherValuesDropIt() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            RunInstancesResponse run = client.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(1).maxCount(1));
            String instanceId = run.instances().getFirst().instanceId();
            try {
                Instance described = describe(client, Filter.builder().name("instance-id").values(instanceId).build())
                        .getFirst();

                for (Map.Entry<String, String> entry : valuesOf(described).entrySet()) {
                    assertNotNull(entry.getValue(), entry.getKey());
                    Filter has = Filter.builder().name(entry.getKey()).values(entry.getValue()).build();
                    Filter lacks = Filter.builder().name(entry.getKey()).values(NO_SUCH_VALUE).build();

                    assertEquals(List.of(instanceId), ids(describe(client, has, instanceFilter(instanceId))),
                            entry.getKey());
                    assertEquals(List.of(), ids(describe(client, lacks, instanceFilter(instanceId))),
                            entry.getKey());
                }
            } finally {
                client.terminateInstances(request -> request.instanceIds(instanceId));
            }
        }
    }

    @Test
    void filtersForValuesNoInstanceHasMatchNone() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            RunInstancesResponse run = client.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(1).maxCount(1));
            String instanceId = run.instances().getFirst().instanceId();
            try {
                Map<String, String> filters = new LinkedHashMap<>();
                filters.put("platform", "windows");
                filters.put("hibernation-options.configured", "true");
                filters.put("enclave-options.enabled", "true");
                filters.put("instance-lifecycle", "spot");
                filters.put("spot-instance-request-id", "sir-12345678");
                filters.put("kernel-id", "aki-12345678");
                filters.put("ramdisk-id", "ari-12345678");
                filters.put("product-code", "abcdefghijklmnopqrstuvwxyz");
                filters.put("outpost-arn", "*");
                filters.put("network-interface.association.carrier-ip", "*");
                filters.put("block-device-mapping.volume-id", "vol-12345678");

                for (Map.Entry<String, String> entry : filters.entrySet()) {
                    Filter filter = Filter.builder().name(entry.getKey()).values(entry.getValue()).build();

                    assertEquals(List.of(), ids(describe(client, filter, instanceFilter(instanceId))),
                            entry.getKey());
                }
            } finally {
                client.terminateInstances(request -> request.instanceIds(instanceId));
            }
        }
    }

    @Test
    void anInstanceASpotRequestLaunchedReportsTheRequestAndAnswersItsFilters() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            RunInstancesResponse run = client.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(1).maxCount(1));
            String onDemandId = run.instances().getFirst().instanceId();
            RequestSpotInstancesResponse requested = client.requestSpotInstances(request -> request.instanceCount(1)
                    .launchSpecification(spec -> spec.imageId("ami-0abcdef1234567890")
                            .instanceType(InstanceType.T3_MICRO)));
            SpotInstanceRequest spotRequest = requested.spotInstanceRequests().getFirst();
            String spotId = spotRequest.instanceId();
            try {
                Instance described = describe(client, instanceFilter(spotId)).getFirst();
                assertEquals(spotRequest.spotInstanceRequestId(), described.spotInstanceRequestId());
                assertEquals(InstanceLifecycleType.SPOT, described.instanceLifecycle());
                assertNull(describe(client, instanceFilter(onDemandId)).getFirst().spotInstanceRequestId());

                Filter byRequest = Filter.builder().name("spot-instance-request-id")
                        .values(spotRequest.spotInstanceRequestId()).build();
                Filter spot = Filter.builder().name("instance-lifecycle").values("spot").build();
                Filter other = Filter.builder().name("spot-instance-request-id").values(NO_SUCH_VALUE).build();
                Filter ours = Filter.builder().name("instance-id").values(spotId, onDemandId).build();

                assertEquals(List.of(spotId), ids(describe(client, byRequest, ours)));
                assertEquals(List.of(spotId), ids(describe(client, spot, ours)));
                assertEquals(List.of(), ids(describe(client, other, ours)));
            } finally {
                client.cancelSpotInstanceRequests(request -> request.spotInstanceRequestIds(
                        spotRequest.spotInstanceRequestId()));
                client.terminateInstances(request -> request.instanceIds(onDemandId, spotId));
            }
        }
    }

    private static Map<String, String> valuesOf(Instance instance) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("image-id", instance.imageId());
        values.put("instance-type", instance.instanceTypeAsString());
        values.put("vpc-id", instance.vpcId());
        values.put("subnet-id", instance.subnetId());
        values.put("private-ip-address", instance.privateIpAddress());
        values.put("monitoring-state", instance.monitoring().stateAsString());
        values.put("metadata-options.http-tokens", instance.metadataOptions().httpTokensAsString());
        values.put("network-interface.network-interface-id",
                instance.networkInterfaces().getFirst().networkInterfaceId());
        values.put("network-interface.subnet-id", instance.networkInterfaces().getFirst().subnetId());
        values.put("network-interface.vpc-id", instance.networkInterfaces().getFirst().vpcId());
        return values;
    }

    private static Filter instanceFilter(String instanceId) {
        return Filter.builder().name("instance-id").values(instanceId).build();
    }

    private static List<Instance> describe(Ec2Client client, Filter... filters) {
        return client.describeInstances(request -> request.filters(filters)).reservations().stream()
                .map(Reservation::instances).flatMap(List::stream).toList();
    }

    private static List<String> ids(List<Instance> instances) {
        return instances.stream().map(Instance::instanceId).toList();
    }
}
