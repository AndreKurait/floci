package io.floci.aws.services.lambda;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;

/**
 * A layer AWS publishes for every account to attach, such as the AWS AppConfig agent and Lambda Insights, attaches to
 * a function by its ARN with no configuration, as on the live service, where a public layer resolves. A layer of
 * that name in any other account is not AWS's and is refused as every foreign ARN is.
 */
@QuarkusTest
class LambdaAwsManagedLayerIntegrationTest {

    private static final String APPCONFIG = "arn:aws:lambda:us-east-1:027255383542:layer:AWS-AppConfig-Extension:356";
    private static final String INSIGHTS = "arn:aws:lambda:us-east-1:580247275435:layer:LambdaInsightsExtension:66";
    private static final String LOOKALIKE = "arn:aws:lambda:us-east-1:017000801446:layer:AWS-AppConfig-Extension:1";
    private static final String OTHER_REGIONS_ACCOUNT =
            "arn:aws:lambda:us-east-1:434848589818:layer:AWS-AppConfig-Extension:1";

    private static String zipBase64() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("handler.py"));
            zos.write("def handler(e, c): return {}".getBytes());
            zos.closeEntry();
        }
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    private static ValidatableResponse create(String name, String... layers) throws Exception {
        StringBuilder list = new StringBuilder();
        for (String layer : layers) {
            list.append(list.isEmpty() ? "" : ",").append('"').append(layer).append('"');
        }
        return given().contentType("application/json").body("""
                {"FunctionName":"%s","Runtime":"python3.12","Role":"arn:aws:iam::000000000000:role/r",
                 "Handler":"handler.handler","Code":{"ZipFile":"%s"},"Layers":[%s]}
                """.formatted(name, zipBase64(), list))
                .when().post("/2015-03-31/functions").then();
    }

    @Test
    void theAppConfigAgentAndLambdaInsightsAttachWithoutAnyConfiguration() throws Exception {
        create("managed-layers-fn", APPCONFIG, INSIGHTS).statusCode(201);

        given().when().get("/2015-03-31/functions/managed-layers-fn/configuration").then().statusCode(200)
                .body("Layers.Arn", hasItem(APPCONFIG))
                .body("Layers.Arn", hasItem(INSIGHTS));
    }

    @Test
    void aLayerOfAnAwsLayersNameInAnotherAccountOrRegionIsStillRefused() throws Exception {
        create("lookalike-layer-fn", LOOKALIKE).statusCode(403).body("__type", containsString("AccessDenied"));
        create("other-region-layer-fn", OTHER_REGIONS_ACCOUNT).statusCode(403);
        create("cross-partition-layer-fn", APPCONFIG.replace("arn:aws:", "arn:aws-cn:")).statusCode(403);
    }
}
