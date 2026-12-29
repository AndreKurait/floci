package io.floci.aws.core.common;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Each JSON service has an error's message in the member AWS has it in, and the SDK reads it from either. */
@QuarkusTest
class ErrorMessageMemberIntegrationTest {

    private static final String ACCOUNT = "000000000257";

    @BeforeAll
    static void sendAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "secretsmanager | GetSecretValue | {\"SecretId\":\"absent\"} | ResourceNotFoundException | Message",
            "secretsmanager | GetSecretValue | {not json | SerializationException | Message",
            "secretsmanager | CreateSecret | {\"Name\":\"a\",\"Tags\":[{\"Key\":\"aws:a\"}]}"
                    + " | InvalidParameterException | Message",
            "AWSGlue | GetDatabase | {\"Name\":\"absent\"} | EntityNotFoundException | Message",
            "TrentService | DescribeKey | {\"KeyId\":\"alias/absent\"} | NotFoundException | message",
            "Logs_20140328 | DescribeLogStreams | {\"logGroupName\":\"absent\"} | ResourceNotFoundException | message"})
    void anErrorHasItsMessageInTheServicesMember(String target, String action, String body, String type,
                                                 String member) {
        Response refused = RestAssuredJsonUtils.awsAction(target, action, body);

        refused.then().statusCode(400);
        JsonPath error = JsonPath.from(refused.asString());
        assertEquals(type, error.getString("__type"), refused.asString());
        assertFalse(error.getString(member).isBlank(), refused.asString());
        assertEquals(2, error.getMap("$").size(), refused.asString());
    }

    @Test
    void theChecksumOfADynamoDbErrorIsOfTheBodySent() {
        Response refused = RestAssuredJsonUtils.awsAction("DynamoDB_20120810", "PutItem", """
                {"TableName":"arn:aws:dynamodb:us-east-1:444455556666:table/absent"}""", "application/x-amz-json-1.0");

        assertFalse(JsonPath.from(refused.asString()).getString("Message").isBlank(), refused.asString());
        CRC32 checksum = new CRC32();
        checksum.update(refused.asString().getBytes(StandardCharsets.UTF_8));
        assertEquals(Long.toString(checksum.getValue()), refused.header("X-Amz-Crc32"));
    }

    @Test
    void theSdkReadsTheMessageFromEitherMember() {
        try (SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT,
                     Region.US_EAST_1);
             GlueClient glue = AwsTestClients.create(GlueClient.builder(), ACCOUNT, Region.US_EAST_1);
             KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            AwsSdkErrors.assertAwsError("ResourceNotFoundException", 400,
                    "Secrets Manager can't find the specified secret.",
                    () -> secrets.getSecretValue(request -> request.secretId("absent")));
            AwsSdkErrors.assertAwsError("EntityNotFoundException", 400, "Database absent not found.",
                    () -> glue.getDatabase(request -> request.name("absent")));
            AwsSdkErrors.assertAwsError("NotFoundException", 400,
                    "Alias arn:aws:kms:us-east-1:" + ACCOUNT + ":alias/absent is not found.",
                    () -> kms.describeKey(request -> request.keyId("alias/absent")));
        }
    }
}
