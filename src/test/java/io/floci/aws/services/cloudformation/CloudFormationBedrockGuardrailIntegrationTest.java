package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.ResourceNotFoundException;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A guardrail of a stack, its version and its policy, as far as the caller may ask Bedrock for them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationBedrockGuardrailIntegrationTest extends CloudFormationEnforcementFixture {

    private BedrockClient bedrock;

    @BeforeEach
    void client() {
        bedrock = AwsTestClients.create(BedrockClient.builder(), account, Region.US_EAST_1, baseUri);
    }

    @AfterEach
    void closeClient() {
        bedrock.close();
    }

    @Test
    void theDocumentedPermissionsMakeChangeAndDeleteAGuardrailWithItsVersionAndPolicy() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("bedrock:CreateGuardrail", "bedrock:UpdateGuardrail",
                "bedrock:DeleteGuardrail", "bedrock:CreateGuardrailVersion", "bedrock:TagResource",
                "bedrock:UntagResource", "bedrock:PutResourcePolicy", "bedrock:DeleteResourcePolicy"));

        deploy("CreateStack", caller, template("one", "stage"), "CREATE_COMPLETE");
        String arn = CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), "Guardrail");
        assertEquals("one", bedrock.getGuardrail(request -> request.guardrailIdentifier(arn).guardrailVersion("1"))
                .blockedInputMessaging());
        assertThat(bedrock.getResourcePolicy(request -> request.resourceArn(arn)).resourcePolicy(),
                containsString("bedrock:ApplyGuardrail"));

        deploy("UpdateStack", caller, template("two", "team"), "UPDATE_COMPLETE");
        assertEquals("two", bedrock.getGuardrail(request -> request.guardrailIdentifier(arn)).blockedInputMessaging());
        assertEquals(List.of("team"), tagKeys(arn));

        deleteStack(caller);
        assertThrows(ResourceNotFoundException.class,
                () -> bedrock.getGuardrail(request -> request.guardrailIdentifier(arn)));
    }

    @Test
    void aCallerWhoMayNotMakeAGuardrailMakesNone() {
        assertCreateRefused(caller(STACKS_ONLY), template("one", "stage"), "bedrock:CreateGuardrail", "");

        assertTrue(bedrock.listGuardrails(request -> { }).guardrails().isEmpty());
    }

    @Test
    void aRefusedUpdateIsRolledBackAndChangesNothing() {
        deploy("CreateStack", root, template("one", "stage"), "CREATE_COMPLETE");
        String arn = CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), "Guardrail");

        deploy("UpdateStack", caller(STACKS_ONLY), template("two", "stage"), "UPDATE_ROLLBACK_COMPLETE");
        assertHolds(arn);
        deploy("UpdateStack", caller(STACKS_ONLY, allow("bedrock:UpdateGuardrail")), template("two", "team"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHolds(arn);
    }

    private void assertHolds(String arn) {
        assertEquals("one", bedrock.getGuardrail(request -> request.guardrailIdentifier(arn)).blockedInputMessaging());
        assertEquals(List.of("stage"), tagKeys(arn));
    }

    private List<String> tagKeys(String arn) {
        return bedrock.listTagsForResource(request -> request.resourceARN(arn)).tags().stream()
                .map(tag -> tag.key()).filter(key -> !key.startsWith("aws:")).toList();
    }

    private String template(String message, String tag) {
        return """
                {"Resources":{
                  "Guardrail":{"Type":"AWS::Bedrock::Guardrail","Properties":{"Name":"guardrail-%s",
                    "BlockedInputMessaging":"%s","BlockedOutputsMessaging":"out",
                    "WordPolicyConfig":{"WordsConfig":[{"Text":"secret"}]},"Tags":[{"Key":"%s","Value":"x"}]}},
                  "Version":{"Type":"AWS::Bedrock::GuardrailVersion","Properties":{
                    "GuardrailIdentifier":{"Fn::GetAtt":["Guardrail","GuardrailId"]}}},
                  "Policy":{"Type":"AWS::Bedrock::ResourcePolicy","Properties":{
                    "ResourceArn":{"Ref":"Guardrail"},"PolicyDocument":{"Version":"2012-10-17","Statement":[{
                      "Effect":"Allow","Principal":{"AWS":{"Fn::Sub":"arn:aws:iam::${AWS::AccountId}:root"}},
                      "Action":"bedrock:ApplyGuardrail","Resource":{"Ref":"Guardrail"}}]}}}},
                 "Outputs":{"Guardrail":{"Value":{"Ref":"Guardrail"}}}}""".formatted(suffix, message, tag);
    }
}
