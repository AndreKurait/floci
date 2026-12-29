package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;

/**
 * With signature validation on, a function URL whose auth type is AWS_IAM takes a signature made for Lambda and no
 * other service's, and one whose auth type is NONE passes a signature on to its function whatever service it names.
 * Lambda runs no function here: the invocation is stubbed.
 */
@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
class LambdaFunctionUrlSignatureIntegrationTest {

    private static final String LATEST = "$LATEST";

    @InjectSpy
    LambdaService lambdaService;

    private final String function = "url-signature-" + UUID.randomUUID();

    @BeforeEach
    void createFunction() {
        byte[] answer = "{\"statusCode\":200,\"body\":\"invoked\"}".getBytes(StandardCharsets.UTF_8);
        doReturn(new InvokeResult(200, null, answer, null, "url-request"))
                .when(lambdaService).invokeArn(any(), any(), eq(InvocationType.RequestResponse));
        given().contentType("application/json").body("""
                {"FunctionName":"%s","Runtime":"nodejs22.x","Handler":"index.handler",
                 "Role":"arn:aws:iam::000000000000:role/lambda-role"}""".formatted(function))
                .post("/2015-03-31/functions").then().statusCode(201);
        given().contentType("application/json").body(Map.of("Name", "live", "FunctionVersion", LATEST))
                .post("/2015-03-31/functions/{name}/aliases", function).then().statusCode(201);
    }

    @AfterEach
    void deleteFunction() {
        given().delete("/2015-03-31/functions/{name}", function).then().statusCode(204);
    }

    @ParameterizedTest
    @ValueSource(strings = {LATEST, "live"})
    void anIamUrlTakesASignatureMadeForLambdaAlone(String qualifier) throws Exception {
        URI url = url("AWS_IAM", qualifier);

        for (boolean presigned : new boolean[]{false, true}) {
            invoke(url, "lambda", presigned).statusCode(200).body(equalTo("invoked"));
            invoke(url, "execute-api", presigned).statusCode(403)
                    .header("x-amzn-ErrorType", "InvalidSignatureException")
                    .body(equalTo("{\"message\":\"Credential should be scoped to correct service: 'lambda'. \"}"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anIamUrlTakesASignatureMadeForItsRegionAlone(boolean presigned) throws Exception {
        URI url = url("AWS_IAM", LATEST);
        AwsRequestSigner signer = AwsRequestSigner.signedAs("test", "test", "lambda");

        invoke(url, signer.inRegion("us-east-1"), presigned).statusCode(200).body(equalTo("invoked"));
        invoke(url, signer.inRegion("eu-west-1"), presigned).statusCode(403)
                .header("x-amzn-ErrorType", "InvalidSignatureException")
                .body(equalTo("{\"message\":\"Credential should be scoped to a valid region. \"}"));
    }

    @Test
    void aRequestWhoseHeaderIsNotWellFormedIsRefused() throws Exception {
        URI url = url("AWS_IAM", LATEST);
        Map<String, String> signed = AwsRequestSigner.signedAs("test", "test", "execute-api")
                .headersFor("GET", url, Map.of(), new byte[0]);
        String parameters = signed.get("Authorization").substring("AWS4-HMAC-SHA256 ".length());
        String lambda = parameters.substring("Credential=".length(), parameters.indexOf(','))
                .replace("/execute-api/", "/lambda/");

        given().header("X-Amz-Date", signed.get("X-Amz-Date"))
                .header("Authorization", "AWS4-HMAC-SHA256 OtherCredential=" + lambda + ", " + parameters)
                .get(url).then().statusCode(400).body("message", containsString("'Credential'"));
    }

    @Test
    void aUrlThatAuthenticatesNobodyPassesAnySignatureOn() throws Exception {
        URI url = url("NONE", LATEST);

        for (boolean presigned : new boolean[]{false, true}) {
            invoke(url, "execute-api", presigned).statusCode(200).body(equalTo("invoked"));
            ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
            verify(lambdaService, atLeastOnce()).invokeArn(any(), event.capture(), eq(InvocationType.RequestResponse));
            assertThat(new String(event.getValue(), StandardCharsets.UTF_8),
                    containsString("/execute-api/aws4_request"));
        }
    }

    private URI url(String authType, String qualifier) {
        String functionUrl = given().contentType("application/json").body(Map.of("AuthType", authType))
                .queryParams(LATEST.equals(qualifier) ? Map.of() : Map.of("Qualifier", qualifier))
                .post("/2021-10-31/functions/{name}/url", function).then().statusCode(201)
                .extract().path("FunctionUrl");
        return URI.create("http://localhost:" + RestAssured.port + "/lambda-url/"
                + URI.create(functionUrl).getHost().split("\\.", 2)[0] + "/hello");
    }

    private static ValidatableResponse invoke(URI url, String service, boolean presigned) throws Exception {
        return invoke(url, AwsRequestSigner.signedAs("test", "test", service), presigned);
    }

    private static ValidatableResponse invoke(URI url, AwsRequestSigner signer, boolean presigned) throws Exception {
        return presigned
                ? given().urlEncodingEnabled(false).get(signer.presignedUri("GET", url, Map.of(), new byte[0])).then()
                : given().filter(signer).get(url).then();
    }
}
