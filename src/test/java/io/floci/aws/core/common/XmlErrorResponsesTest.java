package io.floci.aws.core.common;

import io.floci.aws.services.s3.PreSignedUrlFilter;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class XmlErrorResponsesTest {

    private static final String SENT = "Bad value: a\u0001b";
    private static final String READ = "Bad value: a\uFFFDb";

    static Stream<Arguments> errors() {
        return Stream.of(
                arguments("Query", AwsQueryResponse.error("Invalid", SENT, AwsNamespaces.SNS, 400),
                        "ErrorResponse.Error.Message"),
                arguments("Query, another member", AwsQueryResponse.error("Invalid", "Bad value", AwsNamespaces.SNS, 400,
                        Map.of("Status", SENT)), "ErrorResponse.Error.Status"),
                arguments("Query, before the service", ProtocolErrorResponses.queryXml("Invalid", SENT, 400),
                        "ErrorResponse.Error.Message"),
                arguments("EC2", Ec2ErrorResponses.of("Invalid", SENT, 400), "Response.Errors.Error.Message"),
                arguments("S3, before the service", ProtocolErrorResponses.s3Xml("Invalid", "Bad value", SENT, 400),
                        "Error.Resource"),
                arguments("S3, a presigned URL", PreSignedUrlFilter.errorResponse(400, "Invalid", SENT),
                        "Error.Message"),
                arguments("S3 Control, before the service", IamEnforcementFilter.s3ControlXmlError("Invalid", SENT, 400),
                        "ErrorResponse.Error.Message"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("errors")
    void aCharacterThatXmlCannotCarryLeavesTheErrorReadable(String writer, Response error, String member) {
        assertEquals(READ, XmlPath.from((String) error.getEntity()).getString(member));
    }
}
