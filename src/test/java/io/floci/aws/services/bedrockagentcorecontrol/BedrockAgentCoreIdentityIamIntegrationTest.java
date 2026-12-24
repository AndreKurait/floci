package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesRegex;
import static org.hamcrest.Matchers.not;

/**
 * An AgentCore credential provider or workload identity is checked on its own ARN, by the name a request gives, and on
 * the token vault or directory it is kept in.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockAgentCoreIdentityIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ARNS = "arn:aws:bedrock-agentcore:us-east-1:" + ACCOUNT + ":";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String own = "own-" + run;
    private final String other = "other-" + run;
    private final String user = "agent-" + run;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ApiKeyCredentialProvider | token-vault/default/apikeycredentialprovider/ | \"apiKey\":\"key-value\"",
            "Oauth2CredentialProvider | token-vault/default/oauth2credentialprovider/ | "
                    + "\"credentialProviderVendor\":\"GithubOauth2\",\"oauth2ProviderConfigInput\":"
                    + "{\"githubOauth2ProviderConfig\":{\"clientId\":\"id\",\"clientSecret\":\"key-value\"}}",
            "WorkloadIdentity | workload-identity-directory/default/workload-identity/ | "
                    + "\"allowedResourceOauth2ReturnUrls\":[]"})
    void aRequestIsCheckedOnTheOneItsNameGives(String kind, String resource, String members) {
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user).accessKeyId();
        for (String name : new String[]{own, other}) {
            call(ACCOUNT, "Create" + kind, name, members).statusCode(201);
            cleanup.register(() -> call(ACCOUNT, "Delete" + kind, name, ""));
        }
        String container = resource.substring(0, resource.indexOf("/default/")) + "/default";
        String kept = statement("Allow", "bedrock-agentcore:*", ARNS + container);
        policy(statement("Allow", "bedrock-agentcore:*", ARNS + resource + own) + "," + kept);

        refused(call(caller, "Create" + kind, other + "-new", members), resource + other + "-new");
        refused(call(caller, "Get" + kind, other, ""), resource + other);
        refused(call(caller, "Update" + kind, other, members), resource + other);
        refused(call(caller, "Delete" + kind, other, ""), resource + other);
        call(ACCOUNT, "Get" + kind, other, "").statusCode(200).body("name", equalTo(other));
        call(caller, "Get" + kind, own, "").statusCode(200);
        call(caller, "Update" + kind, own, members).statusCode(200);

        for (String statements : new String[]{statement("Allow", "bedrock-agentcore:*", ARNS + resource + "*"),
                statement("Allow", "bedrock-agentcore:*", "*") + "," + kept.replace("Allow", "Deny")}) {
            policy(statements);
            refused(call(caller, "Create" + kind, own + "-new", members), container);
            refused(call(caller, "Get" + kind, own, ""), container);
            refused(call(caller, "Update" + kind, own, members), container);
            refused(call(caller, "Delete" + kind, own, ""), container);
        }
        policy(statement("Allow", "bedrock-agentcore:*", "*") + ","
                + statement("Deny", "bedrock-agentcore:Delete*", ARNS + resource + own));
        refused(call(caller, "Delete" + kind, own, ""), resource + own);
        call(caller, "Delete" + kind, other, "").statusCode(204);
    }

    /** The tag routes take an ARN of bedrock-agentcore, and check it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ApiKeyCredentialProvider | token-vault/default/apikeycredentialprovider/ | \"apiKey\":\"key-value\"",
            "Oauth2CredentialProvider | token-vault/default/oauth2credentialprovider/ | "
                    + "\"credentialProviderVendor\":\"GithubOauth2\",\"oauth2ProviderConfigInput\":"
                    + "{\"githubOauth2ProviderConfig\":{\"clientId\":\"id\",\"clientSecret\":\"key-value\"}}"})
    void aCredentialProviderTakesTags(String kind, String resource, String members) {
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user).accessKeyId();
        for (String name : new String[]{own, other}) {
            call(ACCOUNT, "Create" + kind, name, members + ",\"tags\":{\"kept\":\"1\"}").statusCode(201);
            cleanup.register(() -> call(ACCOUNT, "Delete" + kind, name, ""));
        }
        policy(statement("Allow", "bedrock-agentcore:TagResource", ARNS + resource + own));

        String tag = "{\"tags\":{\"team\":\"a\"}}";
        refused(tags(caller, tag).post("/tags/{arn}", ARNS + resource + other).then(), resource + other);
        String arn = ARNS + resource + own;
        tags(caller, tag).post("/tags/{arn}", arn).then().statusCode(204);
        call(ACCOUNT, "Update" + kind, own, members).statusCode(200);
        tags(ACCOUNT, "").get("/tags/{arn}", arn).then().statusCode(200)
                .body("tags", equalTo(Map.of("kept", "1", "team", "a")));
        tags(ACCOUNT, "").delete("/tags/{arn}?tagKeys=kept", arn).then().statusCode(204);
        tags(ACCOUNT, "").get("/tags/{arn}", arn).then().body("tags", equalTo(Map.of("team", "a")));
        tags(ACCOUNT, "").get("/tags/{arn}", ARNS + resource + other).then()
                .body("tags", equalTo(Map.of("kept", "1")));
        tags(ACCOUNT, "").get("/tags/{arn}", arn + "-gone").then().statusCode(404);
    }

    @Test
    void anOauth2ProviderAnswersTheSettingsItWasGiven() {
        cleanup.register(() -> call(ACCOUNT, "DeleteOauth2CredentialProvider", own, ""));
        call(ACCOUNT, "CreateOauth2CredentialProvider", own, """
                "credentialProviderVendor": "OktaOauth2", "oauth2ProviderConfigInput": {"includedOauth2ProviderConfig":
                  {"clientId": "id", "clientSecret": "key-value", "issuer": "https://own.example.com",
                   "tokenEndpoint": "https://own.example.com/token"}}
                """).statusCode(201)
                .body(not(containsString("key-value")));
        String discovery = "oauth2ProviderConfigOutput.includedOauth2ProviderConfig.oauthDiscovery."
                + "authorizationServerMetadata.";
        call(ACCOUNT, "GetOauth2CredentialProvider", own, "").statusCode(200)
                .body(discovery + "issuer", equalTo("https://own.example.com"))
                .body(discovery + "tokenEndpoint", equalTo("https://own.example.com/token"))
                .body(discovery + "authorizationEndpoint", equalTo("https://okta.oauth.local/authorize"));
        cleanup.register(() -> call(ACCOUNT, "DeleteOauth2CredentialProvider", other, ""));
        call(ACCOUNT, "CreateOauth2CredentialProvider", other, """
                "credentialProviderVendor": "CustomOauth2", "oauth2ProviderConfigInput": {"customOauth2ProviderConfig":
                  {"clientId": "id", "clientSecret": "key-value",
                   "tokenRefreshConfig": {"refreshBeforeExpirySeconds": 60},
                   "oauthDiscovery": {"discoveryUrl": "https://own.example.com/.well-known/openid-configuration"},
                   "certificateConfigurations": [{"s3": {"uri": "s3://ca/root.pem"}}]}}
                """).statusCode(201)
                .body("oauth2ProviderConfigOutput.customOauth2ProviderConfig.tokenRefreshConfig"
                        + ".refreshBeforeExpirySeconds", equalTo(60))
                .body("oauth2ProviderConfigOutput.customOauth2ProviderConfig.certificateConfigurations[0].s3.uri",
                        equalTo("s3://ca/root.pem"))
                .body(not(containsString("key-value")));
    }

    private RequestSpecification tags(String principal, String body) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(principal, "bedrock-agentcore")).body(body);
    }

    private static void refused(ValidatableResponse answer, String resource) {
        answer.statusCode(403).body("message", matchesRegex(".* on resource: "
                + Pattern.quote(ARNS + resource) + " (because|with an explicit deny) .*"));
    }

    private ValidatableResponse call(String principal, String operation, String name, String members) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(principal, "bedrock-agentcore"))
                .body("{\"name\":\"" + name + "\"" + (members.isEmpty() ? "" : "," + members) + "}")
                .post("/identities/" + operation).then();
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam(), user, "agent", policyOf(statements));
    }

    private static String iam() {
        return EnforcementFixtures.auth(ACCOUNT, "iam");
    }
}
