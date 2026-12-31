package io.floci.aws.core.common;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.Tag;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An answer to a request of the AWS JSON protocols is in their media type, with a body or without one. */
@QuarkusTest
class AwsJsonContentTypeIntegrationTest {

    private static final String JSON_1_0 = "application/x-amz-json-1.0";
    private static final String JSON_1_1 = "application/x-amz-json-1.1";
    private static final String ACCOUNT = "000000000256";

    @ParameterizedTest
    @ValueSource(strings = {JSON_1_0, JSON_1_1})
    void aSuccessWithoutABodyHasTheProtocolsType(String type) {
        Response created = call(type, "TrentService.CreateKey", "{}");
        created.then().statusCode(200);
        String key = JsonPath.from(created.asString()).getString("KeyMetadata.KeyId");

        Response disabled = call(type, "TrentService.DisableKey", "{\"KeyId\":\"" + key + "\"}");

        disabled.then().statusCode(200).body(emptyString());
        assertEquals(type, disabled.header("Content-Type"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            JSON_1_1 + " | secretsmanager.CreateSecret | {\"Name\":\"typed\",\"Tags\":[{\"Key\":\"aws:a\"}]}",
            JSON_1_1 + " | secretsmanager.GetSecretValue | {\"SecretId\":\"absent\"}",
            JSON_1_0 + " | DynamoDB_20120810.DescribeTable | {\"TableName\":\"absent\"}",
            JSON_1_0 + " | AmazonSQS.CreateQueue | {\"QueueName\":\"typed\",\"tags\":{\"aws:a\":\"b\"}}"})
    void aRefusalHasTheProtocolsType(String type, String target, String body) {
        Response refused = call(type, target, body);

        refused.then().statusCode(400);
        assertEquals(type, refused.header("Content-Type"), refused.asString());
        assertTrue(refused.asString().contains("\"__type\""), refused.asString());
    }

    @Test
    void theSdkReadsBoth() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1);
             SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT,
                     Region.US_EAST_1)) {
            String key = kms.createKey().keyMetadata().keyId();
            SdkHttpResponse disabled = kms.disableKey(request -> request.keyId(key)).sdkHttpResponse();
            assertEquals(200, disabled.statusCode());
            assertEquals(JSON_1_1, disabled.firstMatchingHeader("Content-Type").orElse(""));
            AwsSdkErrors.assertAwsError("InvalidParameterException", 400,
                    () -> secrets.createSecret(request -> request.name("typed-sdk").secretString("s")
                            .tags(Tag.builder().key("aws:a").value("b").build())));
        }
    }

    /** Sent without the shared filters, which show a test an AWS JSON answer as plain JSON. */
    private static Response call(String type, String target, String body) {
        return given().noFilters()
                .config(RestAssured.config().encoderConfig(RestAssuredJsonUtils.awsEncoderConfig()))
                .contentType(type).header("X-Amz-Target", target).body(body).post("/");
    }
}
