package io.floci.aws.services.amplifygen3;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.PresignedUploads;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createUser;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.startsWith;

/** A policy that names an app or environment by its ARN or its tags decides the requests that name it by its name. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AmplifyGen3EnforcementIntegrationTest {

    private static final String ACCOUNT = "434343434355";
    private static final String ARNS = "arn:aws:amplifygen3:us-east-1:" + ACCOUNT + ":app/";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/site";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String iam;
    private String user;

    @Test
    void anAppsArnAndTagsDecide() {
        String owned = app("dev");
        String locked = app("prod");
        String key = user();

        policy(statement("Allow", "amplifygen3:*", ARNS + owned) + ","
                + statement("Allow", "amplifygen3:*", ARNS + owned + "/*"));
        gen3(key).when().get("/apps/" + owned).then().statusCode(200);
        gen3(key).when().get("/apps/" + owned + "/environments/preview").then().statusCode(200);
        refused(gen3(key).when().get("/apps/" + locked).then());
        refused(gen3(key).when().get("/apps/" + locked + "/environments/preview").then());

        policy(statement("Allow", "amplifygen3:*", "*") + """
                ,{"Effect":"Deny","Action":"amplifygen3:*","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}""");
        gen3(key).when().get("/apps/" + owned).then().statusCode(200);
        refused(gen3(key).when().get("/apps/" + locked).then());
        refused(gen3(key).when().delete("/apps/" + locked).then());
        gen3(key).when().get("/apps/" + locked + "/environments/preview").then().statusCode(200);
        gen3(ACCOUNT).body("{\"Tags\":{\"stage\":\"prod\"}}").when()
                .post("/tags/{arn}", ARNS + locked + "/environment/preview").then().statusCode(200);
        refused(gen3(key).when().get("/apps/" + locked + "/environments/preview").then());
    }

    @Test
    void aDeploymentsArnAndTagsDecide() {
        String app = app("dev");
        String deployments = "/apps/" + app + "/environments/preview/deployments";
        String upload = gen3(ACCOUNT).body("{\"ZipUpload\":{\"Digest\":\"" + PresignedUploads.sha256(new byte[] {1})
                + "\"}}").when().post("/source-uploads").then().statusCode(200).extract().path("SourceUploadId");
        cleanup.register(() -> gen3(ACCOUNT).when().delete("/source-uploads/" + upload));
        String owned = deployment(deployments, upload, "dev");
        String locked = deployment(deployments, upload, "prod");
        String key = user();

        policy(statement("Allow", "amplifygen3:*", ARNS + app + "/environment/preview/deployment/" + owned));
        gen3(key).when().get(deployments + "/" + owned).then().statusCode(200);
        refused(gen3(key).when().get(deployments + "/" + locked).then());

        policy(statement("Allow", "amplifygen3:*", "*") + """
                ,{"Effect":"Deny","Action":"amplifygen3:*","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}""");
        gen3(key).when().get(deployments + "/" + owned).then().statusCode(200);
        refused(gen3(key).when().get(deployments + "/" + locked).then());
        refused(gen3(key).when().delete(deployments + "/" + locked).then());
    }

    private String deployment(String deployments, String upload, String stage) {
        return gen3(ACCOUNT).body("""
                {"SourceConfig":{"ManualUploadSource":{"SourceUploadId":"%s","SourceType":"PREBUILT_ARTIFACT"}},
                 "Tags":{"stage":"%s"}}""".formatted(upload, stage))
                .when().post(deployments).then().statusCode(200).extract().path("DeploymentId");
    }

    @Test
    void anAppNeedsThePermissionToPassItsRole() {
        String name = uniqueName("gen3");
        String key = user();
        cleanup.register(() -> gen3(ACCOUNT).when().delete("/apps/" + name));

        policy(statement("Allow", "amplifygen3:*", "*"));
        refused(create(key, name, "dev"));
        gen3(ACCOUNT).when().get("/apps/" + name).then().statusCode(404);

        policy(statement("Allow", "amplifygen3:*", "*") + "," + statement("Allow", "iam:PassRole", ROLE));
        create(key, name, "dev").statusCode(200);
    }

    private String user() {
        iam = auth(ACCOUNT, "iam");
        user = uniqueName("gen3-user");
        return createUser(cleanup, endpoint.getPort(), iam, user).accessKeyId();
    }

    private void policy(String statements) {
        putUserPolicy(endpoint.getPort(), iam, user, "scoped", policyOf(statements));
    }

    private String app(String stage) {
        String name = uniqueName("gen3");
        cleanup.register(() -> gen3(ACCOUNT).when().delete("/apps/" + name));
        create(ACCOUNT, name, stage).statusCode(200);
        return name;
    }

    private ValidatableResponse create(String accessKeyId, String name, String stage) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + ROLE + "\"}}";
        return gen3(accessKeyId).body("{\"AppName\":\"" + name + "\",\"Tags\":{\"stage\":\"" + stage
                        + "\"},\"DefaultEnvironmentsConfiguration\":[" + environment.formatted("PRODUCTION") + ","
                        + environment.formatted("PREVIEW") + "]}")
                .when().post("/apps").then();
    }

    private static void refused(ValidatableResponse answer) {
        answer.statusCode(403).header("x-amzn-errortype", startsWith("AccessDeniedException"));
    }

    private RequestSpecification gen3(String accessKeyId) {
        return given().port(endpoint.getPort()).header("Authorization", auth(accessKeyId, "amplifygen3"))
                .contentType("application/json");
    }
}
