package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.servicediscovery.ServiceDiscoveryClient;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AWS::ServiceDiscovery::Instance registers, changes and deregisters an instance of a Cloud Map service. */
@QuarkusTest
class CloudFormationCloudMapInstanceIntegrationTest {

    private static final String BAD_SECRET = """
            , "Bad": {"Type": "AWS::SecretsManager::Secret", "DependsOn": "Web",
              "Properties": {"SecretString": "explicit", "GenerateSecretString": {"PasswordLength": 32}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cloud-map-instance");

    @Test
    void anInstanceIsRegisteredChangedAndDeregistered() {
        String unnamed = """
                , "Unnamed": {"Type": "AWS::ServiceDiscovery::Instance", "Properties": {
                  "ServiceId": {"Ref": "Service"}, "InstanceAttributes": {"AWS_INSTANCE_IPV4": "10.0.0.9"}}}""";
        Stack created = stack.create(template(web("""
                "AWS_INSTANCE_IPV4": "10.0.0.1", "AWS_INSTANCE_PORT": 8080, "stage": "a" """) + unnamed, """
                , "Web": {"Value": {"Ref": "Web"}}, "Unnamed": {"Value": {"Ref": "Unnamed"}}"""));
        String service = output(created, "Service");
        String generated = output(created, "Unnamed");
        assertEquals("web-1", output(created, "Web"));
        assertEquals(Map.of("AWS_INSTANCE_IPV4", "10.0.0.1", "AWS_INSTANCE_PORT", "8080", "stage", "a"),
                attributes(service, "web-1"));
        assertEquals(Map.of("AWS_INSTANCE_IPV4", "10.0.0.9"), attributes(service, generated));

        String changed = web("\"AWS_INSTANCE_IPV4\": \"10.0.0.2\", \"zone\": \"b\"") + unnamed;
        stack.update(template(changed, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("AWS_INSTANCE_IPV4", "10.0.0.2", "zone", "b"), attributes(service, "web-1"));

        stack.update(template(web("\"AWS_INSTANCE_IPV4\": \"10.0.0.3\"") + BAD_SECRET, ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("AWS_INSTANCE_IPV4", "10.0.0.2", "zone", "b"), attributes(service, "web-1"));
        assertEquals(Map.of("AWS_INSTANCE_IPV4", "10.0.0.9"), attributes(service, generated));

        stack.update(template("", ""), "UPDATE_COMPLETE");
        assertTrue(cloudMap().listInstances(request -> request.serviceId(service)).instances().isEmpty());
    }

    @Test
    void anInstanceTheServiceHasIsUpdatedAndGetsItsAttributesBackWhenTheStackFails() {
        String service = output(stack.create(template("", "")), "Service");
        cloudMap().registerInstance(request -> request.serviceId(service).instanceId("web-1")
                .attributes(Map.of("AWS_INSTANCE_IPV4", "10.0.0.5", "owner", "me")));

        String taken = web("\"AWS_INSTANCE_IPV4\": \"10.0.0.6\"");
        stack.update(template(taken + BAD_SECRET, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("AWS_INSTANCE_IPV4", "10.0.0.5", "owner", "me"), attributes(service, "web-1"));

        stack.update(template(taken, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("AWS_INSTANCE_IPV4", "10.0.0.6"), attributes(service, "web-1"));
    }

    private Map<String, String> attributes(String service, String instance) {
        return cloudMap().getInstance(request -> request.serviceId(service).instanceId(instance)).instance()
                .attributes();
    }

    private ServiceDiscoveryClient cloudMap() {
        return stack.client(ServiceDiscoveryClient.builder());
    }

    private static String web(String attributes) {
        return """
                , "Web": {"Type": "AWS::ServiceDiscovery::Instance", "Properties": {"InstanceId": "web-1",
                  "ServiceId": {"Fn::GetAtt": ["Service", "Arn"]}, "InstanceAttributes": {%s}}}"""
                .formatted(attributes);
    }

    private String template(String instances, String outputs) {
        return """
                {"Resources": {
                  "Namespace": {"Type": "AWS::ServiceDiscovery::HttpNamespace", "Properties": {"Name": "%s"}},
                  "Service": {"Type": "AWS::ServiceDiscovery::Service",
                    "Properties": {"Name": "web", "NamespaceId": {"Ref": "Namespace"}}}%s},
                "Outputs": {"Service": {"Value": {"Ref": "Service"}}%s}}"""
                .formatted(stack.name(), instances, outputs);
    }
}
