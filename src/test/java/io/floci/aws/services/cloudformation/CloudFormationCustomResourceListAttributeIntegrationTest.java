package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static io.floci.aws.testing.QueryRequests.postUnsignedQuery;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A list-valued attribute reaches a custom resource as a JSON array in {@code ResourceProperties}, as
 * {@code Fn::GetAtt} gives it on CloudFormation: a hosted zone's {@code NameServers}, which a handler (the CDK's
 * cross-account zone delegation among them) maps over, and a target group's {@code LoadBalancerArns}. Scalars are
 * still stringified.
 */
@QuarkusTest
class CloudFormationCustomResourceListAttributeIntegrationTest {

    private static final String SERVICE_TOKEN = "arn:aws:lambda:us-east-1:000000000000:function:list-attribute-probe";

    private CustomResourceProbe probe;

    @InjectMock
    LambdaService lambdaService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void stubHandler() {
        probe = CustomResourceProbe.stub(lambdaService, SERVICE_TOKEN, "list-attribute-probe").data(event -> Map.of());
    }

    @Test
    void aHostedZonesNameServersAreAnArrayInTheHandlersProperties() {
        String stack = "cr-list-attribute-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources":{
                  "Zone":{"Type":"AWS::Route53::HostedZone","Properties":{"Name":"list-attribute.example.test"}},
                  "Probe":{"Type":"Custom::ListProbe","Properties":{
                    "ServiceToken":"%s",
                    "NameServers":{"Fn::GetAtt":["Zone","NameServers"]},
                    "FirstNameServer":{"Fn::Select":[0,{"Fn::GetAtt":["Zone","NameServers"]}]},
                    "Joined":{"Fn::Join":[",",{"Fn::GetAtt":["Zone","NameServers"]}]},
                    "Enabled":true}}}}
                """.formatted(SERVICE_TOKEN);
        String stackId = XmlParser.extractFirst(postUnsignedQuery(Map.of(
                "Action", "CreateStack", "StackName", stack, "TemplateBody", template)), "StackId", null);
        CfnStackWaits.awaitStatus(stackId, "CREATE_COMPLETE");

        JsonNode properties = probe.events().get(0).get("ResourceProperties");
        JsonNode servers = properties.get("NameServers");
        assertTrue(servers.isArray(), "a list attribute is an array, not a comma-joined string: " + servers);
        assertEquals(4, servers.size(), servers.toString());
        for (JsonNode server : servers) {
            assertTrue(server.isString() && !server.asString().contains(","), server.toString());
        }
        assertEquals(servers.get(0).asString(), properties.get("FirstNameServer").asString());
        assertEquals(String.join(",", servers.get(0).asString(), servers.get(1).asString(), servers.get(2).asString(),
                servers.get(3).asString()), properties.get("Joined").asString());
        assertEquals("true", properties.get("Enabled").asString(), "scalars are still stringified");

        CfnStackWaits.deleteStackAndVerifyStatus(stack, stackId, null);
    }
}
