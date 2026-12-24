package io.floci.aws.services.cloudformation.provisioners;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** The attributes the schema of a type gives as arrays reach a template as arrays. */
class CfnListAttributesTest {

    @ParameterizedTest
    @MethodSource("lists")
    void aListAttributeIsAnArray(CfnResourceProvisioner provisioner, String type, String attribute) {
        assertTrue(provisioner.attributeValue(type, attribute, "a,b").isArray());
        assertEquals("b", provisioner.attributeValue(type, attribute, "a,b").get(1).asString());
    }

    static Stream<Arguments> lists() {
        CfnResourceProvisioner broker = new AmazonMqCfnProvisioner(null, null);
        CfnResourceProvisioner accelerator = new GlobalAcceleratorCfnProvisioner(null);
        return Stream.of(
                arguments(broker, "AWS::AmazonMQ::Broker", "AmqpEndpoints"),
                arguments(broker, "AWS::AmazonMQ::Broker", "ConsoleURLs"),
                arguments(broker, "AWS::AmazonMQ::Broker", "IpAddresses"),
                arguments(broker, "AWS::AmazonMQ::Broker", "MqttEndpoints"),
                arguments(broker, "AWS::AmazonMQ::Broker", "OpenWireEndpoints"),
                arguments(broker, "AWS::AmazonMQ::Broker", "StompEndpoints"),
                arguments(broker, "AWS::AmazonMQ::Broker", "WssEndpoints"),
                arguments(accelerator, "AWS::GlobalAccelerator::Accelerator", "Ipv4Addresses"),
                arguments(accelerator, "AWS::GlobalAccelerator::Accelerator", "Ipv6Addresses"),
                arguments(new LogsDeliveryCfnProvisioner(null), "AWS::Logs::DeliverySource", "ResourceArns"),
                arguments(new NetworkFirewallCfnProvisioner(null), "AWS::NetworkFirewall::Firewall", "EndpointIds"));
    }
}
