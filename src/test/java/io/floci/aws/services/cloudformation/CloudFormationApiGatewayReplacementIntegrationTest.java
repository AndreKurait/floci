package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GatewayResponse;
import software.amazon.awssdk.services.apigateway.model.UsagePlanKey;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** API keys, their places in usage plans, and gateway responses that an update replaces. */
@QuarkusTest
class CloudFormationApiGatewayReplacementIntegrationTest {

    private static final String VALUE = "replaced-value-0123456789";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-apigw-replace");

    @Test
    void anotherNameReplacesTheKeyAndItsPlaceInTheUsagePlan() {
        Stack created = stack.create(keyTemplate("first", "", ""));
        String plan = CfnStackWaits.output(created, "Plan");
        String original = CfnStackWaits.output(created, "Key");

        stack.update(keyTemplate("second", "", CfnStackWaits.failingResourceAfter("PlanKey")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(original), keysOf(plan));
        assertEquals("first", nameOf(original));

        String replaced = CfnStackWaits.output(stack.update(keyTemplate("second", "", ""), "UPDATE_COMPLETE"), "Key");
        assertNotEquals(original, replaced);
        assertEquals(List.of(replaced), keysOf(plan));
        assertEquals("second", nameOf(replaced));
        AwsSdkErrors.assertAwsError("NotFoundException", 404, () -> nameOf(original));
    }

    @Test
    void aKeyWithAValueOfItsOwnIsReplacedByOneWithAnotherValueOnly() {
        String original = CfnStackWaits.output(stack.create(keyTemplate("first", value(VALUE), "")), "Key");

        stack.update(keyTemplate("second", value(VALUE), ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("first", nameOf(original));

        Stack updated = stack.update(keyTemplate("second", value(VALUE + "0"), ""), "UPDATE_COMPLETE");
        assertEquals("second", nameOf(CfnStackWaits.output(updated, "Key")));
        AwsSdkErrors.assertAwsError("NotFoundException", 404, () -> nameOf(original));
    }

    @Test
    void anotherTypeReplacesTheGatewayResponseUnlessItIsCustomisedAlready() {
        String api = CfnStackWaits.output(stack.create(responseTemplate("UNAUTHORIZED", "401", "")), "Api");
        client().putGatewayResponse(request -> request.restApiId(api).responseType("THROTTLED").statusCode("418"));

        stack.update(responseTemplate("ACCESS_DENIED", "403", CfnStackWaits.failingResourceAfter("Response")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("THROTTLED 418", "UNAUTHORIZED 401"), customised(api));

        stack.update(responseTemplate("THROTTLED", "429", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("THROTTLED 418", "UNAUTHORIZED 401"), customised(api));

        stack.update(responseTemplate("ACCESS_DENIED", "403", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("ACCESS_DENIED 403", "THROTTLED 418"), customised(api));
    }

    private ApiGatewayClient client() {
        return stack.client(ApiGatewayClient.builder());
    }

    private String nameOf(String key) {
        return client().getApiKey(request -> request.apiKey(key)).name();
    }

    private List<String> keysOf(String plan) {
        return client().getUsagePlanKeys(request -> request.usagePlanId(plan)).items().stream()
                .map(UsagePlanKey::id).toList();
    }

    private List<String> customised(String api) {
        return client().getGatewayResponses(request -> request.restApiId(api).limit(500)).items().stream()
                .filter(response -> !response.defaultResponse())
                .map(CloudFormationApiGatewayReplacementIntegrationTest::typeAndStatus).sorted().toList();
    }

    private static String typeAndStatus(GatewayResponse response) {
        return response.responseTypeAsString() + " " + response.statusCode();
    }

    private static String value(String value) {
        return ", \"Value\": \"" + value + "\"";
    }

    private static String keyTemplate(String name, String more, String later) {
        return """
                {"Resources": {
                    "Key": {"Type": "AWS::ApiGateway::ApiKey", "Properties": {"Name": "%s"%s}},
                    "Plan": {"Type": "AWS::ApiGateway::UsagePlan"},
                    "PlanKey": {"Type": "AWS::ApiGateway::UsagePlanKey", "Properties": {
                        "KeyId": {"Ref": "Key"}, "UsagePlanId": {"Ref": "Plan"}, "KeyType": "API_KEY"}}%s},
                 "Outputs": {"Key": {"Value": {"Ref": "Key"}}, "Plan": {"Value": {"Ref": "Plan"}}}}
                """.formatted(name, more, later);
    }

    private static String responseTemplate(String type, String status, String later) {
        return """
                {"Resources": {
                    "Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "replaced-responses"}},
                    "Response": {"Type": "AWS::ApiGateway::GatewayResponse", "Properties": {
                        "RestApiId": {"Ref": "Api"}, "ResponseType": "%s", "StatusCode": "%s"}}%s},
                 "Outputs": {"Api": {"Value": {"Ref": "Api"}}}}
                """.formatted(type, status, later);
    }
}
