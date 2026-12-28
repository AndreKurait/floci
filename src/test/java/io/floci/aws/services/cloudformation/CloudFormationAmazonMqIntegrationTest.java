package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.mq.MqClient;
import software.amazon.awssdk.services.mq.model.BrokerState;
import software.amazon.awssdk.services.mq.model.BrokerSummary;
import software.amazon.awssdk.services.mq.model.DescribeBrokerResponse;
import software.amazon.awssdk.services.mq.model.DescribeConfigurationResponse;
import software.amazon.awssdk.services.mq.model.NotFoundException;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The Amazon MQ broker and configuration of a stack. */
@QuarkusTest
class CloudFormationAmazonMqIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-mq");

    @Test
    void aBrokerAndItsConfigurationFollowTheTemplate() {
        MqClient mq = stack.client(MqClient.builder());
        Stack created = stack.create(template(stack.name(), "old", ""));
        String broker = output(created, "Broker");
        String configuration = output(created, "Configuration");
        assertEquals("2", output(created, "Revision"));
        assertEquals("arn:aws:mq:us-east-1:000000000000:broker:" + stack.name() + ":" + broker,
                output(created, "BrokerArn"));
        assertEquals("amqp://localhost:5672", output(created, "Amqp"));
        assertBroker(mq, broker, configuration, "old");
        assertConfiguration(mq, configuration, "old", 2);

        stack.update(template(stack.name(), "new", CfnStackWaits.failingResourceAfter("Broker")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBroker(mq, broker, configuration, "old");
        assertConfiguration(mq, configuration, "old", 2);

        Stack updated = stack.update(template(stack.name(), "new", ""), "UPDATE_COMPLETE");
        assertEquals(broker, output(updated, "Broker"));
        assertEquals(configuration, output(updated, "Configuration"));
        assertEquals("3", output(updated, "Revision"));
        assertBroker(mq, broker, configuration, "new");
        assertConfiguration(mq, configuration, "new", 3);

        String second = stack.name() + "-second";
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        CfnStackWaits.createStack(stacks, second, template(stack.name(), "old", ""), "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stacks, second);
        assertBroker(mq, broker, configuration, "new");

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(NotFoundException.class, () -> mq.describeBroker(r -> r.brokerId(broker)));
        assertThrows(NotFoundException.class, () -> mq.describeConfiguration(r -> r.configurationId(configuration)));
    }

    @Test
    void aBrokerThatAmazonMqDoesNotTakeFailsTheStack() {
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        CfnStackWaits.createStack(stacks, stack.name(), """
                {"Resources": {"Broker": {"Type": "AWS::AmazonMQ::Broker", "Properties": {
                  "BrokerName": "%s", "EngineType": "RABBITMQ", "DeploymentMode": "SINGLE_INSTANCE",
                  "HostInstanceType": "mq.t3.micro", "PubliclyAccessible": false,
                  "Configuration": {"Id": "c-00000000-0000-0000-0000-000000000000"},
                  "Users": [{"Username": "admin", "Password": "Stack-Pass-0123"}]}}}}""".formatted(stack.name()),
                "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stacks, stack.name());
        assertFalse(stack.client(MqClient.builder()).listBrokers(r -> { }).brokerSummaries().stream()
                .map(BrokerSummary::brokerName).toList().contains(stack.name()));
    }

    private static String template(String name, String stage, String more) {
        boolean old = "old".equals(stage);
        return """
                {"Resources": {
                  "Configuration": {"Type": "AWS::AmazonMQ::Configuration", "Properties": {
                    "Name": "%1$s", "EngineType": "RABBITMQ", "Description": "%2$s", "Data": "%3$s",
                    "Tags": [{"Key": "stage", "Value": "%2$s"}, {"Key": "kept", "Value": "1"}]}},
                  "Broker": {"Type": "AWS::AmazonMQ::Broker", "Properties": {
                    "BrokerName": "%1$s", "EngineType": "RABBITMQ", "DeploymentMode": "SINGLE_INSTANCE",
                    "PubliclyAccessible": false, "HostInstanceType": "%4$s", "Logs": {"General": %5$s},
                    "Configuration": {"Id": {"Ref": "Configuration"},
                      "Revision": {"Fn::GetAtt": ["Configuration", "Revision"]}},
                    "Users": [{"Username": "admin", "Password": "Stack-Pass-0123"}],
                    "Tags": [{"Key": "stage", "Value": "%2$s"}, {"Key": "kept", "Value": "1"}]}}%6$s},
                 "Outputs": {
                  "Broker": {"Value": {"Ref": "Broker"}}, "Configuration": {"Value": {"Ref": "Configuration"}},
                  "BrokerArn": {"Value": {"Fn::GetAtt": ["Broker", "Arn"]}},
                  "Amqp": {"Value": {"Fn::Select": [0, {"Fn::GetAtt": ["Broker", "AmqpEndpoints"]}]}},
                  "Revision": {"Value": {"Fn::GetAtt": ["Configuration", "Revision"]}}}}"""
                .formatted(name, stage, data(stage), instanceType(stage), !old, more);
    }

    private static String data(String stage) {
        return Base64.getEncoder().encodeToString(("# " + stage).getBytes(StandardCharsets.UTF_8));
    }

    private static String instanceType(String stage) {
        return "old".equals(stage) ? "mq.t3.micro" : "mq.m5.large";
    }

    private static void assertBroker(MqClient mq, String id, String configuration, String stage) {
        DescribeBrokerResponse broker = mq.describeBroker(r -> r.brokerId(id));
        assertEquals(BrokerState.RUNNING, broker.brokerState());
        assertEquals(instanceType(stage), broker.hostInstanceType());
        assertEquals("new".equals(stage), broker.logs().general());
        assertEquals(true, broker.autoMinorVersionUpgrade());
        assertEquals(configuration, broker.configurations().current().id());
        assertEquals("old".equals(stage) ? 2 : 3, broker.configurations().current().revision());
        assertEquals(Map.of("stage", stage, "kept", "1"), StackTags.others(broker.tags()));
        assertEquals(List.of(), broker.users());
        assertNull(broker.maintenanceWindowStartTime());
    }

    private static void assertConfiguration(MqClient mq, String id, String stage, int revision) {
        DescribeConfigurationResponse configuration = mq.describeConfiguration(r -> r.configurationId(id));
        assertEquals(revision, configuration.latestRevision().revision());
        assertEquals(stage, configuration.latestRevision().description());
        assertEquals(Map.of("stage", stage, "kept", "1"), StackTags.others(configuration.tags()));
        assertEquals(data(stage), mq.describeConfigurationRevision(r -> r.configurationId(id)
                .configurationRevision(String.valueOf(revision))).data());
    }
}
