package io.floci.aws.services.iam;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TrustPolicyDocumentTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            // The text AWS's recording role-explicit-session-duration-and-path-assumed-description-cleared-tag-change
            // -then-not-found sends and reads.
            "{\"Statement\":[{\"Action\":\"sts:AssumeRole\",\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::"
                    + "000000000000:root\"},\"Sid\":\"\"}],\"Version\":\"2012-10-17\"}"
                    + " | {\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"\",\"Effect\":\"Allow\",\"Principal\":"
                    + "{\"AWS\":\"arn:aws:iam::000000000000:root\"},\"Action\":\"sts:AssumeRole\"}]}",
            // What err-service-linked-role-unmodifiable creates and reads.
            "{\"Version\": \"2012-10-17\", \"Statement\": [{\"Action\": [\"sts:AssumeRole\"], \"Effect\": \"Allow\", "
                    + "\"Principal\": {\"Service\": [\"autoscaling.amazonaws.com\"]}}]}"
                    + " | {\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":"
                    + "{\"Service\":\"autoscaling.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}",
            "{\"Statement\":{\"Condition\":{\"StringEquals\":{\"sts:ExternalId\":[\"x\"]}},\"NotAction\":[\"a:B\"],"
                    + "\"NotPrincipal\":{\"AWS\":[\"1\",\"2\"]},\"Effect\":\"Deny\"},\"Id\":\"i\"}"
                    + " | {\"Id\":\"i\",\"Statement\":{\"Effect\":\"Deny\",\"NotPrincipal\":{\"AWS\":[\"1\",\"2\"]},"
                    + "\"NotAction\":\"a:B\",\"Condition\":{\"StringEquals\":{\"sts:ExternalId\":[\"x\"]}}}}",
            "{\"Statement\":[{\"Other\":[1],\"Principal\":\"*\",\"Action\":[\"a:B\",\"a:C\"]}],\"More\":true}"
                    + " | {\"Statement\":[{\"Principal\":\"*\",\"Action\":[\"a:B\",\"a:C\"],\"Other\":[1]}],"
                    + "\"More\":true}"})
    void theElementsStandInOneOrderAndAListOfOneIsItsValue(String stored, String read) {
        assertEquals(read, TrustPolicyDocument.readBack(stored));
        assertEquals(read, TrustPolicyDocument.readBack(read));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "{", "[]", "\"text\"", "{} {}"})
    void anOlderDocumentThatIsNoPolicyIsLeftAlone(String stored) {
        assertEquals(stored, TrustPolicyDocument.readBack(stored));
    }

    @Test
    void aRoleWithoutAPolicyHasNone() {
        assertNull(TrustPolicyDocument.readBack(null));
    }
}
