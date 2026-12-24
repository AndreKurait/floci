package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** An AgentCore credential provider or workload identity is checked on its own ARN, by the name a request gives. */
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
        policy(statement("Allow", "bedrock-agentcore:*", ARNS + resource + own));

        refused(call(caller, "Create" + kind, other + "-new", members), resource + other + "-new");
        refused(call(caller, "Get" + kind, other, ""), resource + other);
        refused(call(caller, "Update" + kind, other, members), resource + other);
        refused(call(caller, "Delete" + kind, other, ""), resource + other);
        call(ACCOUNT, "Get" + kind, other, "").statusCode(200).body("name", equalTo(other));
        call(caller, "Get" + kind, own, "").statusCode(200);
        call(caller, "Update" + kind, own, members).statusCode(200);

        policy(statement("Allow", "bedrock-agentcore:*", "*") + ","
                + statement("Deny", "bedrock-agentcore:Delete*", ARNS + resource + own));
        refused(call(caller, "Delete" + kind, own, ""), resource + own);
        call(caller, "Delete" + kind, other, "").statusCode(204);
    }

    private static void refused(ValidatableResponse answer, String resource) {
        answer.statusCode(403).body("message", containsString(ARNS + resource));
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
