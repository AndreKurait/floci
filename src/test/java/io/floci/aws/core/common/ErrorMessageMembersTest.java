package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ErrorMessageMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CONSTRAINT = "1 validation error detected: Value '' at 'name' failed to satisfy"
            + " constraint: Member must have length greater than or equal to 1";

    // As AWS's evaluation suite records them, by service (wire/<service>).
    @ParameterizedTest
    @CsvSource({
            "secretsmanager.GetSecretValue, ResourceNotFoundException, Message",
            "secretsmanager.GetSecretValue, ValidationException, message",
            "TrentService.DescribeKey, NotFoundException, message",
            "TrentService.DescribeKey, SerializationException, Message",
            "AmazonSSM.GetDocument, InvalidDocument, Message",
            "AWSGlue.GetTable, EntityNotFoundException, Message",
            "Logs_20140328.GetLogEvents, ResourceNotFoundException, message",
            "DynamoDB_20120810.GetItem, com.amazon.coral.service#SerializationException, Message",
            "DynamoDB_20120810.GetItem, com.amazonaws.dynamodb.v20120810#ResourceNotFoundException, message"})
    void anErrorHasItsMessageInTheMemberAwsWritesItIn(String target, String type, String member) {
        ObjectNode error = written(target, new AwsErrorResponse(type, "Said"));

        assertEquals(List.of("__type", member), List.copyOf(error.propertyNames()));
        assertEquals("Said", error.path(member).asString());
    }

    @ParameterizedTest
    @CsvSource({"AWSGlue.GetTable, message, Message", "AnyScaleFrontendService.PutScalingPolicy, Message, Message"})
    void failedConstraintsAreTheFrameworksValidationException(String target, String listed, String own) {
        assertEquals(CONSTRAINT, written(target, new AwsErrorResponse("ValidationException", CONSTRAINT))
                .path(listed).asString());
        assertEquals("No such table", written(target, new AwsErrorResponse("ValidationException", "No such table"))
                .path(own).asString());
    }

    @Test
    void theOtherMembersOfAnErrorStayInPlace() {
        ObjectNode error = MAPPER.createObjectNode().put("__type", "WAFNonexistentItemException")
                .put("message", "Gone").put("Field", "ID");

        assertEquals(List.of("__type", "Message", "Field"),
                List.copyOf(written("AWSWAF_20190729.GetWebACL", error).propertyNames()));
        JsonNode item = MAPPER.createObjectNode().put("pk", "a");
        assertEquals(List.of("__type", "Message", "Item"), List.copyOf(written("DynamoDB_20120810.PutItem",
                new AwsErrorResponseWithItem("TransactionCanceledException", "Cancelled", item)).propertyNames()));
    }

    @Test
    void anErrorTheTableDoesNotNameStaysAsItIs() {
        AwsErrorResponse error = new AwsErrorResponse("SerializationException", "Said");
        assertNull(ErrorMessageMembers.named("NoSuchService_20260101.Get", error, MAPPER));
        assertNull(ErrorMessageMembers.named("secretsmanager", error, MAPPER));
        assertNull(ErrorMessageMembers.named(null, error, MAPPER));
        assertNull(ErrorMessageMembers.named("secretsmanager.GetSecretValue",
                AwsErrorResponse.omittingNullMessage("ResourceNotFoundException", null), MAPPER));
        assertNull(ErrorMessageMembers.named("secretsmanager.GetSecretValue", MAPPER.createObjectNode()
                .put("message", "no type"), MAPPER));
        assertNull(ErrorMessageMembers.named("secretsmanager.GetSecretValue", new byte[0], MAPPER));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"{}", "{\"services\":{}}", "{\"services\":{\"a\":{}}}",
            "{\"services\":{\"a\":{\"Message\":[\"\"]}}}"})
    void aTableWithoutErrorsIsMalformed(String table) {
        JsonNode document = MAPPER.readTree(table);
        assertThrows(IllegalStateException.class, () -> ErrorMessageMembers.read(document));
    }

    private static ObjectNode written(String target, Object error) {
        ObjectNode named = ErrorMessageMembers.named(target, error, MAPPER);
        return named == null ? MAPPER.valueToTree(error) : named;
    }
}
