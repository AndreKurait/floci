package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigateway.OpenApiLocalReferences;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.CfnS3Documents.Location;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.CloudFormationYamlParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Resolves the OpenAPI document a CloudFormation API Gateway resource declares through its
 * {@code Body} (inline) or {@code BodyS3Location} (an object in S3). Shared by
 * {@code AWS::ApiGateway::RestApi} and {@code AWS::ApiGatewayV2::Api}, which both accept the same
 * two properties, so the resolution lives here rather than being duplicated per provisioner.
 */
public final class OpenApiDocuments {

    private OpenApiDocuments() {
    }

    /**
     * The declared OpenAPI document as a resolved JSON tree, or {@code null} when the resource
     * declares neither {@code Body} nor {@code BodyS3Location}. A JSON or YAML body in S3 is
     * fetched and parsed; a malformed one raises a {@code ValidationException}. A document with a
     * {@code $ref} that leaves the document is refused with a {@code BadRequestException}, before
     * the resource creates or changes anything.
     */
    public static JsonNode resolve(JsonNode props, CloudFormationTemplateEngine engine,
                                   CfnS3Documents documents, String region, ObjectMapper objectMapper) {
        JsonNode document = declared(props, engine, documents, region, objectMapper);
        if (document != null) {
            OpenApiLocalReferences.require(document.toString());
        }
        return document;
    }

    private static JsonNode declared(JsonNode props, CloudFormationTemplateEngine engine,
                                     CfnS3Documents documents, String region, ObjectMapper objectMapper) {
        if (props == null) {
            return null;
        }
        if (props.hasNonNull("Body")) {
            return engine.resolveNode(props.get("Body"));
        }
        if (!props.hasNonNull("BodyS3Location")) {
            return null;
        }

        Location location = Location.of(engine.resolveNode(props.get("BodyS3Location")))
                .orElseThrow(() -> new AwsException("ValidationException",
                        "BodyS3Location must resolve to a non-empty S3 location", 400));
        try {
            String content = documents.read(location, region).trim();
            if (content.startsWith("{") || content.startsWith("[")) {
                return objectMapper.readTree(content);
            }
            return new CloudFormationYamlParser(objectMapper).parse(content);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("ValidationException", "Unable to parse OpenAPI document from s3://"
                    + location.bucket() + "/" + location.key(), 400);
        }
    }
}
