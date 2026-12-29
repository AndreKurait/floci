package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Error responses a filter answers with before any controller runs, built in the envelope the caller's wire protocol
 * reads, since the controller that would otherwise render the error never sees the request.
 */
public final class ProtocolErrorResponses {

    private static final String XML_DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>";

    private ProtocolErrorResponses() {
    }

    /**
     * An error outside S3 and EC2, in the shape the caller's protocol reads: a Query {@code ErrorResponse} for a
     * form-encoded request, the request's own encoding for a CBOR call, and JSON otherwise. Query names some failures
     * without the {@code Exception} suffix, and some differently altogether, so it takes its own code.
     */
    public static Response of(WireProtocol protocol, ContainerRequestContext ctx, String queryCode,
                              String code, String message, int status) {
        if (isCbor(protocol)) {
            return cbor(ctx, code, message, status);
        }
        if (protocol == WireProtocol.AWS_QUERY || isFormEncoded(ResteasyRequests.mediaType(ctx))) {
            return queryXml(queryCode, message, status);
        }
        return json(code, message, status);
    }

    /** A Query {@code ErrorResponse}, which the REST-XML services other than S3 answer with too. */
    public static Response queryXml(String code, String message, int status) {
        return queryXml(code, message, status, "Sender");
    }

    /** {@link #queryXml(String, String, int)} with the error's {@code Type}, {@code Receiver} for a server fault. */
    public static Response queryXml(String code, String message, int status, String type) {
        return queryXml(code, message, status, type, AwsRequestIds.current());
    }

    /** {@link #queryXml(String, String, int, String)} naming {@code requestId}, the request's ID in its own shape. */
    public static Response queryXml(String code, String message, int status, String type, String requestId) {
        String xml = new XmlBuilder()
                .start("ErrorResponse")
                  .start("Error")
                    .elem("Type", type)
                    .elem("Code", code)
                    .elem("Message", message)
                  .end("Error")
                  .elem("RequestId", requestId)
                .end("ErrorResponse")
                .build();
        return Response.status(status).type(MediaType.APPLICATION_XML).entity(xml).build();
    }

    /** {@link #s3Error} naming the bucket or object in {@code Resource} when given one. */
    public static Response s3Xml(String code, String message, String resourcePath, int status) {
        return s3Error(status, code, message, xml -> {
            if (resourcePath != null && !resourcePath.isBlank()) {
                xml.elem("Resource", resourcePath);
            }
        }).build();
    }

    /**
     * S3's bare {@code <Error>} body, which every refusal of S3 is written by. {@code details} writes the elements this
     * error has of its own, between its message and the two IDs that end each of them: the request's, and the
     * {@code HostId}, S3's extended request ID, which are the ones the response's headers carry.
     */
    public static Response.ResponseBuilder s3Error(int status, String code, String message,
                                                   Consumer<XmlBuilder> details) {
        XmlBuilder xml = new XmlBuilder()
                .raw(XML_DECLARATION)
                .start("Error")
                  .elem("Code", code)
                  .elem("Message", message);
        details.accept(xml);
        String requestId = AwsRequestIds.s3();
        xml.elem("RequestId", requestId)
           .elem("HostId", requestId)
           .end("Error");
        return Response.status(status).type(MediaType.APPLICATION_XML).entity(xml.build());
    }

    /**
     * An error of S3 Control, which wraps it in an {@code <ErrorResponse>} with the two IDs behind the
     * {@code <Error>}. Its SDK clients read no code from the bare {@code <Error>} S3 answers with.
     */
    public static Response s3ControlError(int status, String code, String message, Consumer<XmlBuilder> details) {
        XmlBuilder xml = new XmlBuilder()
                .raw(XML_DECLARATION)
                .start("ErrorResponse", AwsNamespaces.S3_CONTROL)
                  .start("Error")
                    .elem("Code", code)
                    .elem("Message", message);
        details.accept(xml);
        String requestId = AwsRequestIds.current();
        xml.end("Error")
           .elem("RequestId", requestId)
           .elem("HostId", requestId)
           .end("ErrorResponse");
        return Response.status(status).type(MediaType.APPLICATION_XML).entity(xml.build()).build();
    }

    /**
     * A JSON error in the shape an OpenAPI definition's error wrapper gives it, its {@code message}, {@code type} and
     * {@code code} held in the member {@code errorWrapperMember}: Apache Iceberg's {@code IcebergErrorResponse} holds
     * them in {@code error}.
     */
    public static Response wrappedJson(String errorWrapperMember, String code, String message, int status) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", code);
        error.put("code", status);
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of(errorWrapperMember, error)).build();
    }

    /**
     * A REST-JSON error AWS's front end answers before any service sees the request, naming it in the
     * {@code x-amzn-ErrorType} header alone, as the {@code Missing Authentication Token} an unsigned request gets:
     * the body carries its {@code message} and no {@code __type}.
     */
    public static Response restJson(String errorType, String message, int status) {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .header("x-amzn-ErrorType", errorType)
                .entity(Map.of("message", message)).build();
    }

    /** A JSON error in the shape {@link AwsExceptionMapper} gives every other JSON failure. */
    public static Response json(String code, String message, int status) {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(new AwsErrorResponse(code, message)).build();
    }

    /**
     * A CBOR client cannot read a JSON body, so an error has to arrive in the encoding the request used, the same
     * shape the rpcv2 controller returns for its own errors.
     */
    public static Response cbor(ContainerRequestContext ctx, String code, String message, int status) {
        String requestContentType = ctx.getHeaderString(AwsCborContentTypeFilter.ORIGINAL_CONTENT_TYPE_HEADER);
        if (requestContentType == null) {
            requestContentType = ctx.getHeaderString("Content-Type");
        }
        return CborErrorResponses.of(new AwsException(code, message, status),
                CborErrorResponses.mediaTypeFor(requestContentType), ProtocolClaim.serviceOf(ctx));
    }

    public static boolean isCbor(WireProtocol protocol) {
        return protocol == WireProtocol.RPCV2_CBOR || protocol == WireProtocol.AWS_CBOR_TARGET;
    }

    public static boolean isFormEncoded(MediaType mediaType) {
        return mediaType != null
                && "application".equalsIgnoreCase(mediaType.getType())
                && "x-www-form-urlencoded".equalsIgnoreCase(mediaType.getSubtype());
    }
}
