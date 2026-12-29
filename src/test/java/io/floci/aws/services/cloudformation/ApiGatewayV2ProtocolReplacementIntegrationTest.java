package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.apigatewayv2.model.Api;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** An API's {@code ProtocolType} can't change in place: an update makes a new API with its referenced stage. */
@QuarkusTest
class ApiGatewayV2ProtocolReplacementIntegrationTest extends ApiGatewayV2StackFixture {

    private static final String RETAIN = "\"UpdateReplacePolicy\": \"Retain\",";

    @ParameterizedTest
    @CsvSource({"HTTP, WEBSOCKET", "WEBSOCKET, HTTP"})
    void protocolChangeReplacesApiAndItsReferencedStage(String originalProtocol, String replacementProtocol) {
        create(template(originalProtocol, "initial", ""));
        String original = physicalId("Api");
        assertEquals(Map.of(original, originalProtocol), protocols());

        update(template(replacementProtocol, "updated", ""), "UPDATE_COMPLETE");

        String current = physicalId("Api");
        assertNotEquals(original, current, "ProtocolType is a replacement property");
        assertEquals(Map.of(current, replacementProtocol), protocols());
        assertEquals(List.of("prod"), Child.STAGE.idsIn(current, api));
    }

    @Test
    void nameChangeKeepsApiAndReferencedStage() {
        create(template("HTTP", "initial", ""));
        String original = physicalId("Api");

        update(template("HTTP", "updated", ""), "UPDATE_COMPLETE");

        assertEquals(original, physicalId("Api"));
        assertEquals("updated", api.getApi(r -> r.apiId(original)).name());
        assertEquals(List.of("prod"), Child.STAGE.idsIn(original, api));
    }

    @Test
    void laterResourceFailureRollsBackApiAndReferencedStage() {
        create(template("HTTP", "initial", ""));
        String original = physicalId("Api");

        update(failingAfter("Stage", template("WEBSOCKET", "updated", "")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(original, physicalId("Api"));
        assertEquals(Map.of(original, "HTTP"), protocols(), "Rollback must delete the replacement API");
        assertEquals(List.of("prod"), Child.STAGE.idsIn(original, api));
    }

    @Test
    void retainedOriginalApiSurvivesCommittedReplacement() {
        create(template("HTTP", "initial", RETAIN));
        String original = physicalId("Api");

        update(template("WEBSOCKET", "updated", RETAIN), "UPDATE_COMPLETE");

        String current = physicalId("Api");
        assertEquals(Map.of(original, "HTTP", current, "WEBSOCKET"), protocols());
        assertEquals(List.of("prod"), Child.STAGE.idsIn(current, api));
    }

    @Test
    void changeSetClassifiesProtocolChangeAsReplacement() {
        create(template("HTTP", "initial", ""));

        cfn.createChangeSet(r -> r.stackName(STACK).changeSetName("protocol-change").changeSetType("UPDATE")
                .templateBody(template("WEBSOCKET", "updated", "")));

        assertEquals("True", cfn.describeChangeSet(r -> r.stackName(STACK).changeSetName("protocol-change"))
                .changes().stream().filter(change -> "Api".equals(change.resourceChange().logicalResourceId()))
                .findFirst().orElseThrow().resourceChange().replacementAsString());
    }

    /** The protocol of each API the account has. */
    private Map<String, String> protocols() {
        return api.getApis().items().stream().collect(Collectors.toMap(Api::apiId, Api::protocolTypeAsString));
    }

    private static String template(String protocol, String name, String policy) {
        return """
                {"Resources": {
                  "Api": {"Type": "AWS::ApiGatewayV2::Api", %s "Properties": {
                    "Name": "%s", "ProtocolType": "%s", "RouteSelectionExpression": "%s"}},
                  "Stage": {"Type": "AWS::ApiGatewayV2::Stage", "Properties": {
                    "ApiId": {"Ref": "Api"}, "StageName": "prod"}}}}""".formatted(policy, name, protocol,
                "WEBSOCKET".equals(protocol) ? "$request.body.action" : "${request.method} ${request.path}");
    }
}
