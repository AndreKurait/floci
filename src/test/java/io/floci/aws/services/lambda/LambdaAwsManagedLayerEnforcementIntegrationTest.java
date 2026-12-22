package io.floci.aws.services.lambda;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * Under IAM enforcement, attaching a layer AWS publishes for every account is decided as {@code lambda:GetLayerVersion}
 * on that layer version, which grants it to any principal as a public layer does: the caller's own policy has to allow
 * it, and nothing else is needed.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaAwsManagedLayerEnforcementIntegrationTest {

    private static final String APPCONFIG = "arn:aws:lambda:us-east-1:027255383542:layer:AWS-AppConfig-Extension:356";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @Test
    void aCallerAllowedToGetTheLayerVersionAttachesAnAwsManagedLayer() throws Exception {
        String account = account();
        String role = EnforcementFixtures.createLambdaRole(cleanup, baseUri.getPort(), account);
        String caller = callerAllowed(account, role, "\"lambda:CreateFunction\",\"lambda:GetLayerVersion\"");

        create(caller, account, role).statusCode(201);
    }

    @Test
    void aCallerNotAllowedToGetTheLayerVersionIsRefused() throws Exception {
        String account = account();
        String role = EnforcementFixtures.createLambdaRole(cleanup, baseUri.getPort(), account);
        String caller = callerAllowed(account, role, "\"lambda:CreateFunction\"");

        create(caller, account, role).statusCode(403).body(containsString("lambda:GetLayerVersion"));
    }

    private static String account() {
        return Long.toString(ThreadLocalRandom.current().nextLong(800000000000L, 809999999999L));
    }

    /** An IAM user of {@code account} allowed {@code actions} and to pass {@code role}; its access key ID. */
    private String callerAllowed(String account, String role, String actions) {
        String userName = "layer-user-" + UUID.randomUUID().toString().substring(0, 8);
        String authorization = EnforcementFixtures.auth(account, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), authorization, userName)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, userName, "p", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":[%s],"Resource":"*"},
                  {"Effect":"Allow","Action":"iam:PassRole","Resource":"%s"}]}""".formatted(actions, role));
        return accessKeyId;
    }

    private ValidatableResponse create(String caller, String account, String role) throws Exception {
        String name = "managed-layer-" + UUID.randomUUID().toString().substring(0, 8);
        ValidatableResponse response = given()
                .header("Authorization", EnforcementFixtures.auth(caller, "lambda"))
                .contentType("application/json").body("""
                        {"FunctionName":"%s","Runtime":"python3.12","Role":"%s","Handler":"handler.handler",
                         "Code":{"ZipFile":"%s"},"Layers":["%s"]}""".formatted(name, role, zipBase64(), APPCONFIG))
                .when().post("/2015-03-31/functions").then();
        cleanup.register(() -> given().header("Authorization", EnforcementFixtures.auth(account, "lambda"))
                .delete("/2015-03-31/functions/{name}", name));
        return response;
    }

    private static String zipBase64() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("handler.py"));
            zip.write("def handler(e, c): return {}".getBytes());
            zip.closeEntry();
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
}
