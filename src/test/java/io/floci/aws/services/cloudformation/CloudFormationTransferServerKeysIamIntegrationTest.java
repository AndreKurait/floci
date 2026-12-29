package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The Transfer Family keys on what a server request passes, decided on from the request itself and from the one AWS's
 * handler of {@code AWS::Transfer::Server} sends for a template.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationTransferServerKeysIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "transfer:CreateServer";
    private static final String UPDATE = "transfer:UpdateServer";
    private static final String OTHERS = "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + CREATE + "\",\""
            + UPDATE + "\"]}";

    @Test
    void aServerIsMadeOnlyWithWhatItsRequestMayPass() {
        String caller = transferUser(OTHERS, on("Allow", CREATE, """
                "StringEquals": {"transfer:RequestServerDomain": "EFS", "transfer:RequestServerEndpointType": "PUBLIC",
                  "transfer:RequestSecurityPolicyName": "TransferSecurityPolicy-2024-01"},
                "ForAnyValue:StringEquals": {"transfer:RequestServerProtocols": "SFTP"}"""));
        String asked = "{\"Domain\":\"EFS\",\"EndpointType\":\"PUBLIC\",\"Protocols\":[\"SFTP\"],"
                + "\"SecurityPolicyName\":\"TransferSecurityPolicy-2024-01\"}";

        assertDenied(send(caller, "CreateServer", "{}"), CREATE);
        for (String[] other : new String[][]{{"EFS", "S3"}, {"PUBLIC", "VPC"}, {"SFTP", "AS2"}, {"2024-01", "2018-11"},
                {"\"Domain\":\"EFS\",", ""}, {"\"EndpointType\":\"PUBLIC\",", ""}}) {
            assertDenied(send(caller, "CreateServer", asked.replace(other[0], other[1])), CREATE);
        }
        send(caller, "CreateServer", asked).statusCode(200);
    }

    @Test
    void aServerIsChangedOnlyToWhatItsRequestMayPass() {
        String owner = auth(account, "transfer");
        String server = send(owner, "CreateServer", "{}").statusCode(200).extract().path("ServerId");
        String caller = transferUser(OTHERS, allow(UPDATE), on("Deny", UPDATE,
                "\"ForAnyValue:StringEquals\": {\"transfer:RequestServerProtocols\": \"FTP\"}"));

        assertDenied(send(caller, "UpdateServer", "{\"ServerId\":\"" + server + "\",\"Protocols\":[\"SFTP\",\"FTP\"]}"),
                UPDATE);
        send(caller, "UpdateServer", "{\"ServerId\":\"" + server + "\",\"Protocols\":[\"SFTP\"]}").statusCode(200);
        send(caller, "UpdateServer", "{\"ServerId\":\"" + server + "\",\"Protocols\":[\"ftp\"]}").statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
        send(owner, "DescribeServer", "{\"ServerId\":\"" + server + "\"}").statusCode(200)
                .body("Server.Protocols", equalTo(List.of("SFTP")));
    }

    /** AWS's handler sends PUBLIC, SFTP and its default security policy for a template without them, and no domain. */
    @Test
    void aStacksServerIsAskedForWithTheDefaultsItsHandlerSends() {
        String bare = resource("AWS::Transfer::Server", "");
        assertCreateRefused(caller(STACKS_ONLY, OTHERS, on("Allow", CREATE,
                "\"StringEquals\": {\"transfer:RequestServerEndpointType\": \"VPC\"}")), bare, CREATE, "server/");
        deleteStack(root);
        Map<String, String> domain = caller(STACKS_ONLY, OTHERS, on("Allow", CREATE,
                "\"StringEquals\": {\"transfer:RequestServerDomain\": \"S3\"}"));
        assertCreateRefused(domain, bare, CREATE, "server/");
        deleteStack(root);
        deploy("CreateStack", domain, resource("AWS::Transfer::Server", "\"Domain\": \"S3\""), "CREATE_COMPLETE");
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, OTHERS, on("Allow", CREATE, """
                "StringEquals": {"transfer:RequestServerEndpointType": "PUBLIC",
                  "transfer:RequestSecurityPolicyName": "TransferSecurityPolicy-2018-11"},
                "ForAllValues:StringEquals": {"transfer:RequestServerProtocols": "SFTP"}""")), bare, "CREATE_COMPLETE");
    }

    @Test
    void aStacksServerIsChangedAndChangedBackOnlyByWhoMay() {
        String as2 = resource("AWS::Transfer::Server", "\"Protocols\": [\"AS2\"]");
        String sftp = resource("AWS::Transfer::Server", "");
        deploy("CreateStack", root, as2, "CREATE_COMPLETE");

        // The update that drops the protocols sends the default ones.
        assertUpdateRefused(caller(STACKS_ONLY, OTHERS, allow(UPDATE), denied("SFTP")), sftp);
        // One that changes something else sends the endpoint type too.
        assertUpdateRefused(caller(STACKS_ONLY, OTHERS, on("Allow", UPDATE,
                        "\"StringEquals\": {\"transfer:RequestServerEndpointType\": \"VPC\"}")),
                resource("AWS::Transfer::Server", "\"Protocols\": [\"AS2\"], \"PreAuthenticationLoginBanner\": \"a\""));
        assertUndoRefused(caller(STACKS_ONLY, "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + UPDATE
                + "\",\"sns:CreateTopic\"]}", allow(UPDATE), denied("AS2")), sftp, UPDATE);
    }

    private void assertUpdateRefused(Map<String, String> caller, String template) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + UPDATE));
    }

    private static String denied(String protocol) {
        return on("Deny", UPDATE,
                "\"ForAnyValue:StringEquals\": {\"transfer:RequestServerProtocols\": \"" + protocol + "\"}");
    }

    private static String on(String effect, String action, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Resource\":\"*\",\"Action\":\"" + action + "\",\"Condition\":{"
                + condition + "}}";
    }

    private String transferUser(String... statements) {
        return caller(statements).get("Authorization").replace("/cloudformation/", "/transfer/");
    }

    private ValidatableResponse send(String authorization, String action, String body) {
        return given().port(port()).header("Authorization", authorization)
                .header("X-Amz-Target", "TransferService." + action).contentType("application/x-amz-json-1.1")
                .body(body).when().post("/").then();
    }

    private static void assertDenied(ValidatableResponse response, String action) {
        response.statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("is not authorized to perform: " + action));
    }
}
