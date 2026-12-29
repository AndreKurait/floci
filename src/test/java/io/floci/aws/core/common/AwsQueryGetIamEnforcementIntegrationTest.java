package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AwsQueryGetIamEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({"false,Action", "false,Operation", "true,Action", "true,Operation"})
    void getRequiresPermissionForTheQueryService(boolean presigned, String actionParameter) throws Exception {
        String user = "query-get-" + UUID.randomUUID();
        String admin = auth("000000000000", "iam");
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, baseUri.getPort(), admin, user);
        putPolicy(admin, user, "s3:ListAllMyBuckets");
        describe(credentials, presigned, actionParameter).statusCode(403)
                .contentType("application/xml")
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        putPolicy(admin, user, "elasticloadbalancing:DescribeLoadBalancers");
        describe(credentials, presigned, actionParameter).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("LoadBalancerNotFound"));
    }

    /** The JSON that the instance tools of CloudFormation ask for by GET is decided as the same request by POST. */
    @ParameterizedTest
    @ValueSource(strings = {"DescribeStackResource", "SignalResource"})
    void anInstanceToolNeedsTheActionOnTheStack(String action) {
        String user = "query-tool-" + UUID.randomUUID();
        String stack = "tool-" + UUID.randomUUID();
        String admin = auth("000000000000", "iam");
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, baseUri.getPort(), admin, user);
        AwsRequestSigner signer = AwsRequestSigner.signedAs(credentials.accessKeyId(),
                credentials.secretAccessKey(), "cloudformation");
        String other = "SignalResource".equals(action) ? "DescribeStackResource" : "SignalResource";
        String stacks = "arn:aws:cloudformation:*:*:stack/";

        for (String refused : List.of(statement("Allow", "cloudformation:" + other, stacks + stack + "/*"),
                statement("Allow", "cloudformation:" + action, stacks + stack + "-2/*"))) {
            EnforcementFixtures.putUserPolicy(baseUri.getPort(), admin, user, "tool", policyOf(refused));
            for (ValidatableResponse answer : tool(action, stack, () -> given().filter(signer))) {
                answer.statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
            }
        }
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), admin, user, "tool",
                policyOf(statement("Allow", "cloudformation:" + action, stacks + stack + "/*")));
        for (ValidatableResponse answer : tool(action, stack, () -> given().filter(signer))) {
            answer.statusCode(400).body("Error.Code", equalTo("ValidationError"))
                    .body("Error.Message", containsString(stack));
        }
        // A tool without credentials sends the identity of its instance, which names no caller unless it is signed.
        // The tools ask by GET, so only that has their format.
        List<ValidatableResponse> identity = tool(action, stack,
                () -> given().header("Authorization", "CFN_V1 e30=:c2lnbmF0dXJl"));
        identity.getFirst().statusCode(400).body("Error.Code", equalTo("IncompleteSignature"));
        identity.getLast().statusCode(400).body("ErrorResponse.Error.Code", equalTo("IncompleteSignature"));
    }

    /** The answers to the request of a tool by GET and by POST. */
    private static List<ValidatableResponse> tool(String action, String stack, Supplier<RequestSpecification> caller) {
        Map<String, String> members = Map.of("Action", action, "Version", "2010-05-15", "ContentType", "JSON",
                "StackName", stack, "LogicalResourceId", "Fleet", "UniqueId", "i-1", "Status", "SUCCESS");
        return List.of(caller.get().accept("application/json").queryParams(members).get("/").then(),
                caller.get().contentType("application/x-www-form-urlencoded").formParams(members).post("/").then());
    }

    private static ValidatableResponse describe(EnforcementFixtures.UserCredentials credentials,
                                                boolean presigned, String actionParameter) throws Exception {
        AwsRequestSigner signer = AwsRequestSigner.signedAs(credentials.accessKeyId(),
                credentials.secretAccessKey(), "elasticloadbalancing");
        Map<String, String> query = Map.of(actionParameter, "DescribeLoadBalancers", "Version", "2012-06-01",
                "LoadBalancerNames.member.1", "missing-" + UUID.randomUUID().toString().substring(0, 8));
        if (presigned) {
            return SignedRestRequests.getPresigned(baseUri, signer, query).then();
        }
        return given().filter(signer).queryParams(query).get("/").then();
    }

    private static void putPolicy(String admin, String user, String action) {
        given().header("Authorization", admin).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "PutUserPolicy").formParam("UserName", user)
                .formParam("PolicyName", "query-read")
                .formParam("PolicyDocument", """
                        {"Version":"2012-10-17","Statement":[{
                          "Effect":"Allow","Action":"%s","Resource":"*"
                        }]}
                        """.formatted(action))
                .post("/").then().statusCode(200);
    }
}
