package io.floci.aws.services.cloudformation;

import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.ExternalReferenceProbe;
import io.floci.aws.testing.OpenApiReferences.Shape;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Locale;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.REGION;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stackAction;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * A stack whose API declares an OpenAPI document with a {@code $ref} outside the document fails to create, whichever
 * property carries the document, and leaves no API behind: the document is checked as an import checks it, and what
 * the reference names is never requested. {@code BodyS3Location} and SAM's {@code DefinitionUri} reach the same check
 * with the document read from S3.
 */
@QuarkusTest
class OpenApiExternalReferenceCfnIntegrationTest {

    private static final String REFUSAL = "$ref cannot be used to reference other files.";

    /** The template of each resource type that takes a document, with the stack's name as the API's name and title. */
    enum Declaration {
        REST_API_BODY(Shape.SWAGGER2_JSON, """
                {"Resources":{"Api":{"Type":"AWS::ApiGateway::RestApi","Properties":{
                  "Name":"%1$s","Body":%2$s}}}}
                """),
        HTTP_API_BODY(Shape.SWAGGER2_JSON, """
                {"Resources":{"Api":{"Type":"AWS::ApiGatewayV2::Api","Properties":{
                  "Name":"%1$s","ProtocolType":"HTTP","Body":%2$s}}}}
                """),
        SAM_API_DEFINITION_BODY(Shape.SWAGGER2_JSON, """
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{"Api":{
                  "Type":"AWS::Serverless::Api","Properties":{
                    "Name":"%1$s","StageName":"live","DefinitionBody":%2$s}}}}
                """),
        SAM_HTTP_API_DEFINITION_BODY(Shape.OPENAPI3_JSON, """
                {"Transform":"AWS::Serverless-2016-10-31","Resources":{"Api":{
                  "Type":"AWS::Serverless::HttpApi","Properties":{"DefinitionBody":%2$s}}}}
                """);

        private final Shape shape;
        private final String template;

        Declaration(Shape shape, String template) {
            this.shape = shape;
            this.template = template;
        }
    }

    @Inject
    ApiGatewayService restApis;

    @Inject
    ApiGatewayV2Service httpApis;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @EnumSource(Declaration.class)
    void aStackWhoseDocumentNamesAnotherFileFailsAndReadsNothing(Declaration declaration) {
        String name = "cfn-openapi-reference-" + declaration.name().toLowerCase(Locale.ROOT).replace('_', '-')
                + "-" + Long.toString(System.nanoTime(), 36);
        try (ExternalReferenceProbe probe = new ExternalReferenceProbe()) {
            String document = declaration.shape.document(name, probe.url());
            try {
                stackAction("CreateStack", name, declaration.template.formatted(name, document));

                CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(name);
                assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
                assertThat(CfnStackWaits.failedResourceReason(name), containsString(REFUSAL));
                assertEquals(0, probe.requests(), "nothing the reference names is requested");
            } finally {
                CfnStackWaits.deleteStack(name);
            }
        }
        assertFalse(restApis.getRestApis(REGION).stream().anyMatch(api -> name.equals(api.getName())),
                "no REST API is left");
        assertFalse(httpApis.getApis(REGION).stream().anyMatch(api -> name.equals(api.getName())),
                "no HTTP API is left");
    }
}
