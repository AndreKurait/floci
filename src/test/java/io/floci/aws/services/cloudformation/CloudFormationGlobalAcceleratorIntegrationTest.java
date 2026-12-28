package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.globalaccelerator.GlobalAcceleratorClient;
import software.amazon.awssdk.services.globalaccelerator.model.Accelerator;
import software.amazon.awssdk.services.globalaccelerator.model.AcceleratorAttributes;
import software.amazon.awssdk.services.globalaccelerator.model.AcceleratorNotFoundException;
import software.amazon.awssdk.services.globalaccelerator.model.EndpointDescription;
import software.amazon.awssdk.services.globalaccelerator.model.EndpointGroup;
import software.amazon.awssdk.services.globalaccelerator.model.Listener;
import software.amazon.awssdk.services.globalaccelerator.model.PortOverride;
import software.amazon.awssdk.services.globalaccelerator.model.PortRange;
import software.amazon.awssdk.services.globalaccelerator.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::GlobalAccelerator::Accelerator}, {@code Listener} and {@code EndpointGroup}. */
@QuarkusTest
class CloudFormationGlobalAcceleratorIntegrationTest {

    private static final String OWNER = "741649500014";
    private static final State ONE = new State("""
            "Name": "one", "IpAddressType": "DUAL_STACK", "IpAddresses": ["198.51.100.7"], "FlowLogsEnabled": true,
            "FlowLogsS3Bucket": "logs", "FlowLogsS3Prefix": "one", "Tags": [{"Key": "Step", "Value": "one"}]""",
            "\"Protocol\": \"TCP\", \"PortRanges\": [{\"FromPort\": 80, \"ToPort\": 81}], "
                    + "\"ClientAffinity\": \"SOURCE_IP\"", """
            "EndpointConfigurations": [{"EndpointId": "eipalloc-1", "Weight": 10}], "TrafficDialPercentage": 50,
            "HealthCheckPort": 8080, "HealthCheckProtocol": "HTTP", "HealthCheckPath": "/up",
            "HealthCheckIntervalSeconds": 10, "ThresholdCount": 5,
            "PortOverrides": [{"ListenerPort": 80, "EndpointPort": 8080}]""");
    private static final State TWO = new State("""
            "Name": "two", "IpAddressType": "DUAL_STACK", "IpAddresses": ["198.51.100.7"], "Enabled": false,
            "Tags": [{"Key": "Step", "Value": "two"}]""",
            "\"Protocol\": \"UDP\", \"PortRanges\": [{\"FromPort\": 53, \"ToPort\": 53}]", """
            "EndpointConfigurations": [{"EndpointId": "eipalloc-2"}]""");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-accelerator");

    /** The properties of the accelerator, the listener and the endpoint group, but for the ARN of its parent. */
    private record State(String accelerator, String listener, String group) {
    }

    @Test
    void theyChangeInPlaceAndRollBackWithTheirAddresses() {
        Stack created = stack.create(template(ONE, "us-east-1", ""));
        assertEquals(output(created, "Accelerator"), output(created, "AcceleratorArn"));
        Accelerator accelerator = accelerator(created);
        assertEquals(accelerator.dnsName(), output(created, "DnsName"));
        assertEquals(accelerator.dualStackDnsName(), output(created, "DualStackDnsName"));
        assertEquals(String.join(",", accelerator.ipSets().get(0).ipAddresses()), output(created, "Ipv4Addresses"));
        assertEquals(String.join(",", accelerator.ipSets().get(1).ipAddresses()), output(created, "Ipv6Addresses"));
        assertThat(output(created, "Ipv4Addresses"), containsString("198.51.100.7,"));
        assertOne(created, accelerator);

        String failing = CfnStackWaits.failingResourceAfter("Group");
        stack.update(template(TWO, "us-east-1", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertOne(created, accelerator);

        Stack updated = stack.update(template(TWO, "us-east-1", ""), "UPDATE_COMPLETE");
        Accelerator changed = accelerator(updated);
        assertEquals("two", changed.name());
        assertEquals(false, changed.enabled());
        assertEquals(accelerator.ipSets(), changed.ipSets());
        assertEquals(false, attributes(updated).flowLogsEnabled());
        assertEquals(Map.of("Step", "two"), tags(updated));
        assertEquals("UDP", listener(updated).protocolAsString());
        assertEquals("NONE", listener(updated).clientAffinityAsString());
        assertEquals(List.of(PortRange.builder().fromPort(53).toPort(53).build()), listener(updated).portRanges());
        EndpointGroup defaults = group(updated);
        assertEquals("eipalloc-2", defaults.endpointDescriptions().getFirst().endpointId());
        assertEquals(128, defaults.endpointDescriptions().getFirst().weight());
        assertEquals(100f, defaults.trafficDialPercentage());
        assertEquals(53, defaults.healthCheckPort());
        assertEquals("TCP", defaults.healthCheckProtocolAsString());
        assertEquals("/", defaults.healthCheckPath());
        assertEquals(30, defaults.healthCheckIntervalSeconds());
        assertEquals(3, defaults.thresholdCount());
        assertEquals(List.of(), defaults.portOverrides());

        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), second, "{\"Resources\": {\"Second\": "
                + group('"' + output(updated, "Listener") + '"', "us-east-1", TWO.group()) + "}}", "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString("already exists"));
        CfnStackWaits.deleteStack(second);
        assertEquals("eipalloc-2", group(updated).endpointDescriptions().getFirst().endpointId());

        Stack moved = stack.update(template(TWO, "eu-west-1", ""), "UPDATE_COMPLETE");
        assertNotEquals(output(updated, "Group"), output(moved, "Group"));
        assertEquals("eu-west-1", group(moved).endpointGroupRegion());
        assertEquals(1, client().listEndpointGroups(request -> request.listenerArn(output(moved, "Listener")))
                .endpointGroups().size());
    }

    @Test
    void anEnabledAcceleratorIsDeletedUnlessItHasAListenerOfItsOwn() {
        Stack created = stack.create("{\"Resources\": {\"Accelerator\": " + accelerator(ONE.accelerator())
                + "}, \"Outputs\": {\"Accelerator\": {\"Value\": {\"Ref\": \"Accelerator\"}}}}");
        String arn = output(created, "Accelerator");
        String listener = client().createListener(request -> request.acceleratorArn(arn).protocol("TCP")
                .portRanges(PortRange.builder().fromPort(80).toPort(80).build())).listener().listenerArn();
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        stacks.deleteStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(stacks, stack.name(), "DELETE_FAILED");
        assertEquals(true, accelerator(created).enabled());

        client().deleteListener(request -> request.listenerArn(listener));
        CfnStackWaits.deleteStack(stack.name());
        assertThrows(AcceleratorNotFoundException.class, () -> accelerator(created));
    }

    /** What an endpoint group holds of another account's endpoint does not say which attachment permits it. */
    @Test
    void anEndpointOfAnotherAccountComesBackWhileAnAttachmentPermitsIt() {
        String balancer = "arn:aws:elasticloadbalancing:us-west-2:" + OWNER + ":loadbalancer/net/web/" + stack.name();
        try (GlobalAcceleratorClient owner =
                AwsTestClients.create(GlobalAcceleratorClient.builder(), OWNER, Region.US_WEST_2)) {
            String attachment = owner.createCrossAccountAttachment(request -> request.name(stack.name())
                    .principals("000000000000").resources(resource -> resource.endpointId(balancer))
                    .idempotencyToken(stack.name())).crossAccountAttachment().attachmentArn();
            State shared = new State(ONE.accelerator(), ONE.listener(), """
                    "EndpointConfigurations": [{"EndpointId": "%s", "AttachmentArn": "%s", "Weight": 10}]"""
                    .formatted(balancer, attachment));
            Stack created = stack.create(template(shared, "us-east-1", ""));
            assertEquals(List.of(balancer), endpoints(created));

            String failing = CfnStackWaits.failingResourceAfter("Group");
            stack.update(template(TWO, "us-east-1", failing), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of(balancer), endpoints(created));
            assertEquals(10, group(created).endpointDescriptions().getFirst().weight());

            owner.deleteCrossAccountAttachment(request -> request.attachmentArn(attachment));
            stack.update(template(TWO, "us-east-1", failing), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of(), endpoints(created));
            assertEquals("one", accelerator(created).name());
        }
    }

    private List<String> endpoints(Stack from) {
        return group(from).endpointDescriptions().stream().map(EndpointDescription::endpointId).toList();
    }

    private GlobalAcceleratorClient client() {
        return stack.client(GlobalAcceleratorClient.builder());
    }

    private void assertOne(Stack from, Accelerator created) {
        Accelerator accelerator = accelerator(from);
        assertEquals("one", accelerator.name());
        assertEquals(true, accelerator.enabled());
        assertEquals(created.ipSets(), accelerator.ipSets());
        assertEquals(created.dualStackDnsName(), accelerator.dualStackDnsName());
        assertEquals(AcceleratorAttributes.builder().flowLogsEnabled(true).flowLogsS3Bucket("logs")
                .flowLogsS3Prefix("one").build(), attributes(from));
        assertEquals(Map.of("Step", "one"), tags(from));
        Listener listener = listener(from);
        assertEquals("TCP", listener.protocolAsString());
        assertEquals("SOURCE_IP", listener.clientAffinityAsString());
        assertEquals(List.of(PortRange.builder().fromPort(80).toPort(81).build()), listener.portRanges());
        EndpointGroup group = group(from);
        assertEquals("eipalloc-1", group.endpointDescriptions().getFirst().endpointId());
        assertEquals(10, group.endpointDescriptions().getFirst().weight());
        assertEquals(50f, group.trafficDialPercentage());
        assertEquals(8080, group.healthCheckPort());
        assertEquals("HTTP", group.healthCheckProtocolAsString());
        assertEquals("/up", group.healthCheckPath());
        assertEquals(10, group.healthCheckIntervalSeconds());
        assertEquals(5, group.thresholdCount());
        assertEquals(List.of(PortOverride.builder().listenerPort(80).endpointPort(8080).build()),
                group.portOverrides());
    }

    private Accelerator accelerator(Stack from) {
        return client().describeAccelerator(request -> request.acceleratorArn(output(from, "Accelerator")))
                .accelerator();
    }

    private AcceleratorAttributes attributes(Stack from) {
        return client().describeAcceleratorAttributes(request -> request.acceleratorArn(output(from, "Accelerator")))
                .acceleratorAttributes();
    }

    private Map<String, String> tags(Stack from) {
        return client().listTagsForResource(request -> request.resourceArn(output(from, "Accelerator"))).tags()
                .stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private Listener listener(Stack from) {
        return client().describeListener(request -> request.listenerArn(output(from, "Listener"))).listener();
    }

    private EndpointGroup group(Stack from) {
        return client().describeEndpointGroup(request -> request.endpointGroupArn(output(from, "Group")))
                .endpointGroup();
    }

    private static String accelerator(String properties) {
        return "{\"Type\": \"AWS::GlobalAccelerator::Accelerator\", \"Properties\": {" + properties + "}}";
    }

    private static String group(String listener, String region, String properties) {
        return """
                {"Type": "AWS::GlobalAccelerator::EndpointGroup", "Properties": {"ListenerArn": %s,
                  "EndpointGroupRegion": "%s", %s}}""".formatted(listener, region, properties);
    }

    private static String template(State state, String region, String more) {
        return """
                {"Resources": {"Accelerator": %s,
                  "Listener": {"Type": "AWS::GlobalAccelerator::Listener", "Properties": {
                    "AcceleratorArn": {"Ref": "Accelerator"}, %s}},
                  "Group": %s%s},
                 "Outputs": {"Accelerator": {"Value": {"Ref": "Accelerator"}},
                  "Listener": {"Value": {"Ref": "Listener"}}, "Group": {"Value": {"Ref": "Group"}},
                  "AcceleratorArn": {"Value": {"Fn::GetAtt": ["Accelerator", "AcceleratorArn"]}},
                  "DnsName": {"Value": {"Fn::GetAtt": ["Accelerator", "DnsName"]}},
                  "DualStackDnsName": {"Value": {"Fn::GetAtt": ["Accelerator", "DualStackDnsName"]}},
                  "Ipv4Addresses": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Accelerator", "Ipv4Addresses"]}]}},
                  "Ipv6Addresses": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Accelerator", "Ipv6Addresses"]}]}}}}"""
                .formatted(accelerator(state.accelerator()), state.listener(), group("{\"Ref\": \"Listener\"}", region,
                        state.group()), more);
    }
}
