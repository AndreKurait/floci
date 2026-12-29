package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The customer managed key a stack's user pool is encrypted at rest with is used as who the stack acts as, and kept with
 * the user pool's other settings.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationCognitoAtRestKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String OWN = allow("cognito-idp:*");
    private static final List<String> USES = List.of("kms:DescribeKey", "kms:Encrypt", "kms:Decrypt", "kms:ReEncryptFrom",
            "kms:ReEncryptTo", "kms:GenerateDataKeyWithoutPlaintext");

    private final KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    private final String first = key();
    private final String second = key();

    // Catches: a stack that drops the key, has its user pool take one neither its role nor its caller may use, or asks
    // for the key where an update leaves the user pool's settings alone.
    @Test
    void aStacksUserPoolNeedsItsKeyOfWhoTheStackActsAs() {
        createAs(caller(STACKS_ONLY, OWN), template(first, "one", ""), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(reason(), containsString("is not authorized to perform: kms:DescribeKey on resource: " + first));
        assertEquals(List.of(), pools());
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, OWN, using(first)), template(first, "one", ""), "CREATE_COMPLETE");
        assertEquals(managed(first), key(pools().getFirst()));
        deploy("UpdateStack", caller(STACKS_ONLY, OWN), template(second, "one", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(managed(first), key(pools().getFirst()));
        deploy("UpdateStack", caller(STACKS_ONLY, OWN), template(first, "two", ""), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, OWN, using(second)), template(second, "two", ""), "UPDATE_COMPLETE");
        assertEquals(managed(second), key(pools().getFirst()));
        deleteStack(caller(STACKS_ONLY, OWN));
        assertEquals(List.of(), pools());
    }

    // Catches: a rollback that leaves the user pool with the key of the update that failed.
    @Test
    void aRollbackPutsTheKeyBack() {
        deploy("CreateStack", root, template(first, "one", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", root, template(second, "one", failingResourceAfter("Pool")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(managed(first), key(pools().getFirst()));
        deleteStack(root);
    }

    /** A key whose policy lets Amazon Cognito use it for the user pools of the account. */
    private String key() {
        String policy = """
                {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::%1$s:root"}, "Action": "kms:*",
                   "Resource": "*"},
                  {"Effect": "Allow", "Principal": {"Service": "cognito-idp.amazonaws.com"},
                   "Action": ["%2$s"], "Resource": "*",
                   "Condition": {"StringEquals": {"aws:SourceAccount": "%1$s"}}}]}"""
                .formatted(account, String.join("\", \"", USES));
        return kms.createKey(create -> create.policy(policy)).keyMetadata().arn();
    }

    private static String using(String key) {
        return String.join(",", USES.stream().map(action -> statement("Allow", action, key)).toList());
    }

    private static Map<String, String> managed(String key) {
        return Map.of("KeyType", "CUSTOMER_MANAGED_KEY", "KmsKeyArn", key);
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private List<String> pools() {
        return cognito("ListUserPools", "{\"MaxResults\": 10}").extract().path("UserPools.Id");
    }

    private Map<String, String> key(String pool) {
        return cognito("DescribeUserPool", "{\"UserPoolId\": \"" + pool + "\"}").extract()
                .path("UserPool.KeyConfiguration");
    }

    private ValidatableResponse cognito(String action, String body) {
        return given().port(port()).header("Authorization", auth(account, "cognito-idp"))
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action).body(body).post("/").then()
                .statusCode(200);
    }

    private static String template(String key, String tag, String more) {
        return """
                {"Resources": {
                  "Pool": {"Type": "AWS::Cognito::UserPool", "Properties": {"UserPoolName": "kept",
                    "UserPoolTags": {"step": "%s"},
                    "KeyConfiguration": {"KeyType": "CUSTOMER_MANAGED_KEY", "KmsKeyArn": "%s"}}}%s}}"""
                .formatted(tag, key, more);
    }
}
