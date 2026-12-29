package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The refusals here are those AWS's emulator evaluation suite recorded of Secrets Manager. */
class SecretsManagerRequestShapesTest {

    private static final String INVALID_NAME = "Invalid name. Must be a valid name containing alphanumeric characters, "
            + "or any of the following: -/_+=.@!";
    private static final String TOKEN = "11111111-2222-3333-4444-555555555555";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "GetSecretValue | {'SecretId':'s','VersionId':'v1'} | "
                    + "Value 'v1' at 'versionId' … Member must have length greater than or equal to 32",
            "ListSecrets | {'NextToken':''} | "
                    + "Value '' at 'nextToken' … Member must have length greater than or equal to 1",
            "ListSecrets | {'MaxResults':0} | "
                    + "Value '0' at 'maxResults' … Member must have value greater than or equal to 1",
            "ListResourcePolicies | {'SecretId':'s','MaxResults':101} | "
                    + "Value '101' at 'maxResults' … Member must have value less than or equal to 100",
            "RotateSecret | {'SecretId':'s','RotationRules':{'AutomaticallyAfterDays':0}} | "
                    + "Value '0' at 'rotationRules.automaticallyAfterDays' … "
                    + "Member must have value greater than or equal to 1",
            "AssociateCrossAccountReplica | {'SecretId':'s','CrossAccountReplicaARN':'rrrrrrrrrrrrrrrrrrrr',"
                    + "'ReplicaRestriction':'AnyOrg'} | Value 'AnyOrg' at 'replicaRestriction' … "
                    + "Member must satisfy enum value set: [NoRestriction, SameOrg]",
            "ListSecrets | {'Filters':[{'Key':'no-such-key','Values':['x']}]} | "
                    + "Value 'no-such-key' at 'filters.1.member.key' … Member must satisfy enum value set: "
                    + "[all, owning-service, name, tag-key, description, tag-value, primary-region]",
            "ListSecrets | {'Filters':[{'Key':'name','Values':[]}]} | "
                    + "Value '[]' at 'filters.1.member.values' … Member must have length greater than or equal to 1",
            "CreateSecret | {'Name':'s','AddReplicaRegions':[]} | "
                    + "Value '[]' at 'addReplicaRegions' … Member must have length greater than or equal to 1",
            "CreateSecret | {'Name':'s','AddReplicaRegions':[{'Region':'us-west-2a'}]} | "
                    + "Value 'us-west-2a' at 'addReplicaRegions.1.member.region' … "
                    + "Member must satisfy regular expression pattern: ^([a-z]+-)+\\d+$",
            "RemoveRegionsFromReplication | {'SecretId':'s','RemoveReplicaRegions':[' us-west-2']} | "
                    + "Value '[ us-west-2]' at 'removeReplicaRegions' … Member must satisfy constraint: "
                    + "[Member must have length less than or equal to 128, "
                    + "Member must have length greater than or equal to 1, "
                    + "Member must satisfy regular expression pattern: ^([a-z]+-)+\\d+$]",
            "BatchGetSecretValue | {'SecretIdList':['']} | "
                    + "Value '[]' at 'secretIdList' … Member must satisfy constraint: "
                    + "[Member must have length less than or equal to 2048, "
                    + "Member must have length greater than or equal to 1]",
            "UntagResource | {'SecretId':'s'} | Value null at 'tagKeys' … Member must not be null",
            "CreateSecret | {'Name':'s','SecretString':''} | "
                    + "Value at 'secretString' … Member must have length greater than or equal to 1",
            "CreateSecret | {'Name':'s','SecretBinary':''} | "
                    + "Value at 'secretBinary' … Member must have length greater than or equal to 1",
            "PutSecretValue | {'SecretId':'s','RotationToken':'11111111-2222-3333-4444-5555555555_5'} | "
                    + "Value at 'rotationToken' … Member must satisfy regular expression pattern: ^[a-zA-Z0-9\\-]+$"})
    void aRequestOutsideTheModelIsRefused(String operation, String request, String violation) {
        assertRefused("1 validation error detected: " + violation.replace("…", "failed to satisfy constraint:"),
                operation, request);
    }

    @Test
    void theViolationsOfARequestAreToldTogetherAPatternBeforeALength() {
        assertRefused("2 validation errors detected: Value '' at 'policyName' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [0-9A-Za-z\\-\\_]+; "
                        + "Value '' at 'policyName' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 1",
                "DeleteResourcePolicy", "{'SecretId':'s','PolicyName':''}");
    }

    @Test
    void aLongValueIsQuotedToItsSixtyFourthCharacter() {
        assertRefused("1 validation error detected: Value '" + "7".repeat(64) + " ...' at 'clientRequestToken' failed "
                        + "to satisfy constraint: Member must have length less than or equal to 64",
                "UpdateSecret", "{'SecretId':'s','ClientRequestToken':'" + "7".repeat(65) + "'}");
        assertRefused("1 validation error detected: Value '[" + "k".repeat(63) + " ...' at 'tagKeys' failed to satisfy "
                        + "constraint: Member must satisfy constraint: [Member must have length less than or equal to "
                        + "128, Member must have length greater than or equal to 1]",
                "UntagResource", "{'SecretId':'s','TagKeys':['" + "k".repeat(129) + "']}");
        String filter = "{'Key':'name','Values':['sim2real-probe-secretsmanager-fltcount-x']}";
        assertRefused("1 validation error detected: Value "
                        + "'[Filter(key=name, values=[sim2real-probe-secretsmanager-fltcount ...' at 'filters' failed to "
                        + "satisfy constraint: Member must have length less than or equal to 10",
                "ListSecrets", "{'Filters':[" + (filter + ",").repeat(10) + filter + "]}");
    }

    @Test
    void theValueOfASecretMayHaveTheModelsLength() {
        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode().put("Name", "s");
        request.put("SecretBinary", Base64.getEncoder().encodeToString(new byte[65_536]));
        assertDoesNotThrow(() -> SecretsManagerRequestShapes.check("CreateSecret", request));

        request.put("SecretBinary", Base64.getEncoder().encodeToString(new byte[65_537]));
        AwsException binary = assertThrows(AwsException.class,
                () -> SecretsManagerRequestShapes.check("CreateSecret", request));
        assertEquals("1 validation error detected: Value at 'secretBinary' failed to satisfy constraint: "
                + "Member must have length less than or equal to 65536", binary.getMessage());

        request.remove("SecretBinary");
        request.put("SecretString", "s".repeat(65_537));
        AwsException text = assertThrows(AwsException.class,
                () -> SecretsManagerRequestShapes.check("CreateSecret", request));
        assertEquals("1 validation error detected: Value at 'secretString' failed to satisfy constraint: "
                + "Member must have length less than or equal to 65536", text.getMessage());
    }

    @Test
    void theLengthOfAKeyIsToldInTheWordsOfKms() {
        String keyId = "k".repeat(2049);
        assertRefused("KMS validation failed - 1 validation error detected: Value '" + keyId + "' at 'keyId' failed to "
                + "satisfy constraint: Member must have length less than or equal to 2048",
                "CreateSecret", "{'Name':'s','KmsKeyId':'" + keyId + "'}");
    }

    /** What Secrets Manager answers for these itself, the operation does. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "GetSecretValue | {'SecretId':''}",
            "BatchGetSecretValue | {'Filters':[{'Key':'tag_value','Values':['x']}]}",
            "BatchGetSecretValue | {'Filters':[{'Key':'name','Values':[]}]}",
            "UntagResource | {'SecretId':'s','TagKeys':[]}",
            "ValidateResourcePolicy | {'ResourcePolicy':'{}'}",
            "CreateSecret | {'Name':'s','Description':'','KmsKeyId':'','ClientRequestToken':'" + TOKEN + "'}",
            "GetRandomPassword | {'PasswordLength':'32'}",
            "GetRandomPassword | {'PasswordLength':'long'}",
            "CreateSecret | {'Name':'s','SecretString':7,'SecretBinary':'not base64!'}",
            "NoSuchOperation | {}"})
    void aRequestTheModelHasNothingAgainstPasses(String operation, String request) {
        assertDoesNotThrow(() -> SecretsManagerRequestShapes.check(operation, json(request)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "has spaces", "hash#x",
            "arn:aws:secretsmanager:us-west-2:123456789012:name-AbCdEf",
            "arn:aws:secretsmanager:us-west-2:123456789012:parameter:name",
            "arn:aws:s3:::name"})
    void aSecretIdThatIsNoNameAndNoArnOfASecretIsRefused(String secretId) {
        assertInvalidName(SecretsManagerRequestShapes.refusalOfSecretId(secretId));
    }

    @ParameterizedTest
    @ValueSource(strings = {"path/of_a+name=1.2@x-y", "rds!db-1",
            "arn:aws:secretsmanager:us-west-2:123456789012:secret:rds!db-1-AbCdEf",
            "arn:aws-us-gov:secretsmanager:us-gov-west-1:123456789012:secret:name"})
    void aSecretIdMayBeANameOrTheArnOfASecret(String secretId) {
        assertEquals(Optional.empty(), SecretsManagerRequestShapes.refusalOfSecretId(secretId));
    }

    @Test
    void theLengthOfASecretIdDecidesItsRefusal() {
        assertEquals(Optional.empty(), SecretsManagerRequestShapes.refusalOfSecretId("s".repeat(512)));
        assertInvalidName(SecretsManagerRequestShapes.refusalOfSecretId("s".repeat(513)));
        assertInvalidName(SecretsManagerRequestShapes.refusalOfSecretId("s".repeat(1024)));
        AwsException tooLong = SecretsManagerRequestShapes.refusalOfSecretId("s".repeat(1025)).orElseThrow();
        assertEquals("InvalidParameterException", tooLong.getErrorCode());
        assertEquals("SecretId exceeds size limit.", tooLong.getMessage());
    }

    private static void assertInvalidName(Optional<AwsException> refusal) {
        assertEquals("ValidationException", refusal.orElseThrow().getErrorCode());
        assertEquals(INVALID_NAME, refusal.orElseThrow().getMessage());
    }

    private static void assertRefused(String message, String operation, String request) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> SecretsManagerRequestShapes.check(operation, json(request)));
        assertEquals("ValidationException", refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        assertEquals(message, refusal.getMessage());
    }

    private static ObjectNode json(String singleQuoted) {
        return (ObjectNode) JacksonConfig.jsonMapper().readTree(singleQuoted.replace('\'', '"'));
    }
}
