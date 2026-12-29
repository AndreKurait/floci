package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * The policy of a gateway's key has "permissions that allow the gateway service role to perform the following actions"
 * (https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/gateway-encryption.html). With IAM enforcement on, a
 * gateway is given a customer managed key only where its role, which has to trust AgentCore, may use it, and a refused
 * request changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockAgentCoreGatewayKeyIamIntegrationTest {

    private static final String AGENTCORE = "bedrock-agentcore.amazonaws.com";
    /** In the order they are asked for. */
    private static final List<String> NEEDED =
            List.of("kms:GenerateDataKey", "kms:DescribeKey", "kms:Decrypt", "kms:CreateGrant");
    /** The statements of the guide's example key policy for the gateway's role. */
    private static final String GUIDE = """
            {"Effect":"Allow","Principal":{"AWS":"<role>"},"Action":["kms:DescribeKey"],"Resource":"*",
             "Condition":{"StringEquals":{"kms:ViaService":["bedrock-agentcore.us-east-1.amazonaws.com"]}}},
            {"Effect":"Allow","Principal":{"AWS":"<role>"},"Action":["kms:Decrypt","kms:GenerateDataKey"],
             "Resource":"*",
             "Condition":{"StringEquals":{"kms:ViaService":["bedrock-agentcore.us-east-1.amazonaws.com"]},
              "StringLike":{"kms:EncryptionContext:aws:bedrock-agentcore-gateway:arn":"<gateway>"}}},
            {"Effect":"Allow","Principal":{"AWS":"<role>"},"Action":"kms:CreateGrant","Resource":"*",
             "Condition":{"StringEquals":{"kms:ViaService":["bedrock-agentcore.us-east-1.amazonaws.com"],
               "kms:GrantConstraintType":"EncryptionContextSubset"},
              "ForAllValues:StringEquals":{"kms:GrantOperations":["Decrypt","GenerateDataKey"]},
              "StringLike":{"kms:EncryptionContext:aws:bedrock-agentcore-gateway:arn":"<gateway>"}}}""";

    /** The requests that have a gateway use a key: the last gives a gateway that has the key another role. */
    enum Request {
        CREATE, UPDATE_KEY, UPDATE_ROLE
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(750000000000L, 759999999999L));
    private String caller;
    private String key;
    private String first;
    private String gateway;

    @BeforeEach
    void open() {
        String user = uniqueName("gateways-");
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user).accessKeyId();
        // Not a permission on the key: the gateway's role is asked for them.
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "gateways",
                policyOf(statement("Allow", List.of("bedrock-agentcore:*", "iam:PassRole"), "*")));
        try (KmsClient kms = kms()) {
            key = kms.createKey().keyMetadata().arn();
        }
        first = role(AGENTCORE, statement("Allow", NEEDED, "*"));
    }

    // Catches: a permission of the guide's list that the role is not asked for, one asked for that isn't on it, one
    // asked of the caller, or a gateway that a refused request makes or changes.
    @ParameterizedTest
    @EnumSource
    void aGatewayUnderAKeyNeedsThePermissionsOfItsRole(Request request) {
        prepare(request);
        for (String missing : NEEDED) {
            assertRefused(request, role(AGENTCORE, statement("Allow",
                    NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key)), missing);
        }
        assertRefused(request, role(AGENTCORE), NEEDED.getFirst());
        assertGiven(request, role(AGENTCORE, statement("Allow", NEEDED, key)));
    }

    // Catches: a request that the guide's own key policy doesn't allow, or one that it allows for another gateway,
    // another endpoint or a grant of other operations.
    @Test
    void theKeyPolicyOfTheGuideAllowsWhatItSays() {
        String role = role(AGENTCORE);
        String mine = "arn:aws:bedrock-agentcore:us-east-1:" + account + ":gateway/tools-*";
        for (String[] changed : new String[][] {
                {mine, mine.replace("tools-", "others-"), "kms:GenerateDataKey"},
                {"bedrock-agentcore.us-east-1", "bedrock-agentcore.us-west-2", "kms:GenerateDataKey"},
                {"\"EncryptionContextSubset\"", "\"EncryptionContextEquals\"", "kms:CreateGrant"},
                {"[\"Decrypt\",\"GenerateDataKey\"]", "[\"Decrypt\"]", "kms:CreateGrant"}}) {
            keyPolicy(GUIDE.replace("<role>", role).replace("<gateway>", mine).replace(changed[0], changed[1]));
            assertRefused(Request.CREATE, role, changed[2]);
        }
        keyPolicy(GUIDE.replace("<role>", role).replace("<gateway>", mine));
        assertGiven(Request.CREATE, role);
    }

    // Catches: a condition on what the guide doesn't say of the grant taken as met.
    @Test
    void aConditionOnWhoTheGrantIsForAllowsNothing() {
        String grant = statement("Allow", "kms:CreateGrant", key);
        assertRefused(Request.CREATE, role(AGENTCORE, statement("Allow", NEEDED.subList(0, 3), key),
                grant.substring(0, grant.lastIndexOf('}')) + """
                        ,"Condition":{"StringLike":{"kms:GranteePrincipal":"*"}}}"""), "kms:CreateGrant");
    }

    // Catches: a role that is gone or that AgentCore can't assume used for the key.
    @ParameterizedTest
    @EnumSource
    void aRoleThatDoesNotTrustAgentCoreUsesNoKey(Request request) {
        prepare(request);
        for (String role : List.of(role("events.amazonaws.com", statement("Allow", "*", "*")),
                "arn:aws:iam::" + account + ":role/" + uniqueName("none-"))) {
            send(request, role).statusCode(400).header("X-Amzn-Errortype", "ValidationException")
                    .body("message", equalTo("Gateway service is not authorized to perform AssumeRole on Gateway role"));
            assertNothingChanged(request);
        }
    }

    // Catches: a refusal for the key's state that a policy could explain, or the other way round.
    @Test
    void aDisabledKeyIsNamedOnlyToARoleThatMayUseIt() {
        try (KmsClient kms = kms()) {
            kms.disableKey(disable -> disable.keyId(key));
        }
        assertRefused(Request.CREATE, role(AGENTCORE), NEEDED.getFirst());
        send(Request.CREATE, first).statusCode(403).header("X-Amzn-Errortype", "AccessDeniedException")
                .body("message", equalTo(key + " is disabled."));
        assertNothingChanged(Request.CREATE);
    }

    // Catches: the role asked for a key where the gateway is given nothing new to use.
    @Test
    void anUpdateOfNeitherKeyNorRoleAndAGatewayWithoutAKeyNeedNoPermission() {
        String role = role(AGENTCORE, statement("Allow", NEEDED, key));
        assertGiven(Request.CREATE, role);
        EnforcementFixtures.query(RestAssured.port, auth(account, "iam"), "PutRolePolicy", "RoleName",
                role.substring(role.lastIndexOf('/') + 1), "PolicyName", "p", "PolicyDocument",
                policyOf(statement("Deny", "kms:*", "*"))).statusCode(200);

        put(body(role, key).replace("{", "{\"description\": \"changed\", ")).statusCode(202);
        read().body("description", equalTo("changed")).body("kmsKeyArn", equalTo(key));
        put(body(role, null)).statusCode(202);
        read().body("kmsKeyArn", nullValue());
    }

    /** Makes the gateway {@code request} updates, with the first role, and under the key where that stays. */
    private void prepare(Request request) {
        if (request != Request.CREATE) {
            gateway = post(body(first, request == Request.UPDATE_ROLE ? key : null)).statusCode(202)
                    .extract().path("gatewayId");
        }
    }

    private void assertRefused(Request request, String role, String action) {
        send(request, role).statusCode(400).header("X-Amzn-Errortype", "ValidationException")
                .body("message", allOf(startsWith("Failed to encrypt data with the Gateway encryption key, User: "),
                        containsString(role.substring(role.lastIndexOf('/') + 1)),
                        containsString("is not authorized to perform: " + action + " on resource: " + key)));
        assertNothingChanged(request);
    }

    private void assertNothingChanged(Request request) {
        if (request == Request.CREATE) {
            given().header("Authorization", auth(account, "bedrock-agentcore")).get("/gateways/").then()
                    .statusCode(200).body("items", hasSize(0));
            return;
        }
        read().body("roleArn", equalTo(first))
                .body("kmsKeyArn", request == Request.UPDATE_ROLE ? equalTo(key) : nullValue());
    }

    private void assertGiven(Request request, String role) {
        String id = send(request, role).statusCode(202).extract().path("gatewayId");
        gateway = id;
        read().body("roleArn", equalTo(role)).body("kmsKeyArn", equalTo(key));
    }

    private ValidatableResponse send(Request request, String role) {
        return request == Request.CREATE ? post(body(role, key)) : put(body(role, key));
    }

    private static String body(String role, String kmsKeyArn) {
        return "{\"name\": \"tools\", \"authorizerType\": \"NONE\", \"roleArn\": \"" + role
                + (kmsKeyArn == null ? "\"}" : "\", \"kmsKeyArn\": \"" + kmsKeyArn + "\"}");
    }

    private ValidatableResponse post(String body) {
        return given().contentType("application/json").header("Authorization", auth(caller, "bedrock-agentcore"))
                .body(body).post("/gateways/").then();
    }

    private ValidatableResponse put(String body) {
        return given().contentType("application/json").header("Authorization", auth(caller, "bedrock-agentcore"))
                .body(body).put("/gateways/" + gateway + "/").then();
    }

    private ValidatableResponse read() {
        return given().header("Authorization", auth(account, "bedrock-agentcore")).get("/gateways/" + gateway + "/")
                .then().statusCode(200);
    }

    private String role(String trusted, String... statements) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", uniqueName("gateway-role-"),
                serviceTrust(trusted), policyOf(String.join(",", statements)));
    }

    /** Gives the key {@code statements} beside the account's own use of it to manage the key. */
    private void keyPolicy(String statements) {
        try (KmsClient kms = kms()) {
            kms.putKeyPolicy(put -> put.keyId(key).policyName("default").policy(policyOf("""
                    {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},%s"""
                    .formatted(account, statements))));
        }
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }
}
