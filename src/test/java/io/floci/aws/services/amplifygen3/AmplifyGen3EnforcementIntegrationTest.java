package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.PresignedUploads;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createBucket;
import static io.floci.aws.testing.EnforcementFixtures.createRole;
import static io.floci.aws.testing.EnforcementFixtures.createUser;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A policy that names a resource by its ARN or its tags decides the requests that name it by its name. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AmplifyGen3EnforcementIntegrationTest {

    private static final String ACCOUNT = "434343434355";
    private static final String ARNS = "arn:aws:amplifygen3:us-east-1:" + ACCOUNT + ":app/";
    private static final String INTEGRATIONS =
            "arn:aws:amplifygen3:us-east-1:" + ACCOUNT + ":integration-configuration/";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/site";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Gen3AccessLogs accessLogs;

    @Inject
    Gen3BranchStore branches;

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
        makeRole();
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

    @Test
    void aDomainsArnAndTagsDecide() {
        String app = app("dev");
        String domains = "/apps/" + app + "/domains";
        String www = "www." + app + ".test";
        String key = user();

        policy(statement("Allow", "amplifygen3:*", ARNS + app + "/domain/" + www));
        gen3(key).body(domain(www, "dev", "https://one.test")).when().post(domains).then().statusCode(201)
                .body("DomainAssociationArn", equalTo(ARNS + app + "/domain/" + www));
        refused(gen3(key).body(domain("shop." + app + ".test", "dev", "https://one.test")).when().post(domains)
                .then());
        gen3(ACCOUNT).body(domain("shop." + app + ".test", "prod", "https://one.test")).when().post(domains).then()
                .statusCode(201);
        gen3(key).when().get(domains + "/" + www).then().statusCode(200);
        refused(gen3(key).when().get(domains).then());
        refused(gen3(key).when().get("/domains").then());

        policy(statement("Allow", "amplifygen3:*", "*") + """
                ,{"Effect":"Deny","Action":"amplifygen3:*","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}""");
        String locked = domains + "/shop." + app + ".test";
        gen3(key).when().get(domains + "/" + www).then().statusCode(200);
        refused(gen3(key).when().get(locked).then());
        refused(gen3(key).body("{\"Routing\":{\"redirect\":{\"TargetUrl\":\"https://two.test\",\"StatusCode\":"
                + "\"HTTP_301\"}}}").when().patch(locked).then());
        refused(gen3(key).when().delete(locked).then());
        gen3(ACCOUNT).when().get(locked).then().statusCode(200)
                .body("Routing.redirect.TargetUrl", equalTo("https://one.test"));
    }

    @Test
    void anIntegrationsArnAndTagsDecide() {
        String owned = integration("dev");
        String locked = integration("prod");
        String key = user();

        policy(statement("Allow", "amplifygen3:*", INTEGRATIONS + owned));
        gen3(key).when().get("/integration-configurations/" + owned).then().statusCode(200);
        refused(gen3(key).when().get("/integration-configurations/" + locked).then());
        refused(gen3(key).when().get("/integration-configurations").then());

        policy(statement("Allow", "amplifygen3:*", "*") + """
                ,{"Effect":"Deny","Action":"amplifygen3:*","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/stage":"prod"}}}""");
        gen3(key).when().get("/integration-configurations/" + owned).then().statusCode(200);
        refused(gen3(key).when().get("/integration-configurations/" + locked).then());
        refused(gen3(key).when().delete("/integration-configurations/" + locked).then());
        gen3(ACCOUNT).when().get("/integration-configurations/" + locked).then().statusCode(200);
    }

    private String integration(String stage) {
        String name = uniqueName("gen3");
        cleanup.register(() -> gen3(ACCOUNT).when().delete("/integration-configurations/" + name));
        gen3(ACCOUNT).body("""
                {"IntegrationName":"%s","IntegrationTypeId":"custom","Tags":{"stage":"%s"},
                 "EnvironmentVariables":[{"Key":"A","Value":"1"}]}""".formatted(name, stage)).when()
                .post("/integration-configurations").then().statusCode(200);
        return name;
    }

    private static String domain(String name, String stage, String target) {
        return """
                {"DomainName":"%s","DnsManagementType":"MANUAL","Tags":{"stage":"%s"},
                 "Routing":{"redirect":{"TargetUrl":"%s","StatusCode":"HTTP_301"}}}""".formatted(name, stage, target);
    }

    /** A visitor has no AWS credentials, and IAM decides alone who may route the site. */
    @Test
    void aSiteIsServedToAnyoneAndRoutedByWhoMay() throws Exception {
        makeRole();
        String app = app("dev");
        String environment = "/apps/" + app + "/environments/preview";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.html"));
            zip.write("<h1>hi</h1>".getBytes(StandardCharsets.UTF_8));
        }
        String digest = PresignedUploads.sha256(bytes.toByteArray());
        JsonPath upload = gen3(ACCOUNT).body("{\"ZipUpload\":{\"Digest\":\"" + digest + "\"}}").when()
                .post("/source-uploads").then().statusCode(200).extract().jsonPath();
        String uploadId = upload.getString("SourceUploadId");
        cleanup.register(() -> gen3(ACCOUNT).when().delete("/source-uploads/" + uploadId));
        PresignedUploads.put(URI.create(upload.getString("ZipUpload.UploadUrl")), digest, bytes.toByteArray())
                .statusCode(200);
        String deployment = deployment(environment + "/deployments", uploadId, "dev");
        await().atMost(Duration.ofSeconds(30)).until(() -> gen3(ACCOUNT).when()
                .get(environment + "/deployments/" + deployment).then().statusCode(200).extract().path("Status"),
                equalTo("SUCCEEDED"));

        given().port(endpoint.getPort()).header("Host", deployment + "--" + app + ".amplify.app").when().get("/")
                .then().statusCode(200).body(equalTo("<h1>hi</h1>"));

        String key = user();
        String alias = environment + "/aliases/preview";
        String cache = "{\"AppName\":\"" + app + "\",\"EnvironmentName\":\"preview\",\"DeploymentId\":\"" + deployment
                + "\",\"CacheTags\":[\"a\"]}";
        policy(statement("Allow", "amplifygen3:*", ARNS + app + "/environment/preview/alias/preview"));
        gen3(key).when().get(alias).then().statusCode(200)
                .body("AliasArn", equalTo(ARNS + app + "/environment/preview/alias/preview"));
        refused(gen3(key).when().get(environment + "/aliases").then());
        refused(gen3(key).body(cache).when().post("/runtime/reset-cache").then());

        policy(statement("Allow", "amplifygen3:*", ARNS + app + "/environment/preview/deployment/" + deployment));
        gen3(key).body(cache).when().post("/runtime/reset-cache").then().statusCode(202);
        refused(gen3(key).when().get(alias).then());
        refused(gen3(key).body("{\"RoutingConfig\":[{\"DeploymentId\":\"" + deployment + "\",\"Weight\":100}]}")
                .when().patch(alias).then());
        refused(gen3(key).when().post(alias + "/rollout/cancel").then());
        refused(gen3(key).when().delete(alias).then());
        gen3(ACCOUNT).when().get(alias).then().statusCode(200);

        policy(statement("Allow", "amplifygen3:*", ARNS + app + "/domain/*"));
        gen3(key).body("{\"DomainName\":\"www." + app + ".test\",\"DnsManagementType\":\"MANUAL\",\"Routing\":"
                        + "{\"alias\":{\"AliasArn\":\"" + ARNS + app + "/environment/preview/alias/preview\"}}}").when()
                .post("/apps/" + app + "/domains").then().statusCode(201);
    }

    /** The execution role of every app here, which a deployment needs Amplify to assume. */
    private void makeRole() {
        createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", ROLE.substring(ROLE.lastIndexOf('/') + 1), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":"amplifygen3.amazonaws.com"},"Action":"sts:AssumeRole"}]}""",
                policyOf(statement("Deny", "*", "*")));
    }

    private String deployment(String deployments, String upload, String stage) {
        return gen3(ACCOUNT).body("""
                {"SourceConfig":{"ManualUploadSource":{"SourceUploadId":"%s","SourceType":"PREBUILT_ARTIFACT"}},
                 "Tags":{"stage":"%s"}}""".formatted(upload, stage))
                .when().post(deployments).then().statusCode(200).extract().path("DeploymentId");
    }

    /** "If you use your own bucket, its bucket policy must let CloudWatch Logs (delivery.logs.amazonaws.com) write". */
    @Test
    void aBucketGetsTheAccessLogsOnlyWhileItsPolicyLetsThemIn() {
        String app = app("dev");
        String bucket = uniqueName("gen3-logs-");
        createBucket(cleanup, endpoint.getPort(), auth(ACCOUNT, "s3"), bucket);
        gen3(ACCOUNT).body("""
                {"Web":{"AccessLogConfig":{"S3Config":{"Status":"ENABLED","SamplingRate":100,
                 "BucketArn":"arn:aws:s3:::%s"}}}}""".formatted(bucket)).when()
                .patch("/apps/" + app + "/environments/preview").then().statusCode(200);

        assertEquals(0, filesAfterAVisit(app, bucket));
        letIn(bucket, "434343434356");
        assertEquals(0, filesAfterAVisit(app, bucket));
        letIn(bucket, ACCOUNT);
        assertEquals(1, filesAfterAVisit(app, bucket));
    }

    private int filesAfterAVisit(String app, String bucket) {
        RequestScopes.runAs(ACCOUNT, "us-east-1", () -> accessLogs.add(app, "preview", "us-east-1",
                new Gen3AccessLogs.Visited(Instant.parse("2026-12-28T10:00:00Z"), "id", "127.0.0.1", "curl", "GET", "/",
                        null, app + ".amplify.app", "HTTP/1.1", null, 0, 200, 12, "text/html", 3)));
        accessLogs.deliver();
        return s3().when().get("/" + bucket + "?list-type=2").then().statusCode(200).extract().xmlPath()
                .getInt("ListBucketResult.KeyCount");
    }

    /** Gives {@code bucket} the policy that "Logs sent to Amazon S3" has for the logs of {@code account}. */
    private void letIn(String bucket, String account) {
        s3().body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":"delivery.logs.amazonaws.com"},"Action":"s3:PutObject",
                 "Resource":"arn:aws:s3:::%s/AWSLogs/%s/*","Condition":{
                 "StringEquals":{"s3:x-amz-acl":"bucket-owner-full-control","aws:SourceAccount":"%3$s"},
                 "ArnLike":{"aws:SourceArn":"arn:aws:logs:us-east-1:%3$s:delivery-source:*"}}}]}"""
                .formatted(bucket, ACCOUNT, account)).when().put("/" + bucket + "?policy").then().statusCode(200);
    }

    private RequestSpecification s3() {
        return given().port(endpoint.getPort()).header("Authorization", auth(ACCOUNT, "s3"));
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

    @Test
    void aNetworkConnectorNeedsThePermissionToPassItsRole() {
        String key = user();
        String connector = "{\"NetworkConnectorName\":\"" + uniqueName("gen3") + "\",\"SubnetIds\":"
                + "[\"subnet-0123456789abcdef0\"],\"SecurityGroupIds\":[\"sg-0123456789abcdef0\"],"
                + "\"NetworkConnectorRoleArn\":\"" + ROLE + "\"}";

        policy(statement("Allow", "amplifygen3:*", "*"));
        refused(gen3(key).body(connector).when().post("/network-connectors").then());

        policy(statement("Allow", "amplifygen3:*", "*") + "," + statement("Allow", "iam:PassRole", ROLE));
        gen3(key).body(connector).when().post("/network-connectors").then().statusCode(400)
                .header("x-amzn-errortype", startsWith("ValidationException"));
    }

    /** A browser opens the link without AWS credentials, so only who may start the flow gets one that works. */
    @Test
    void aGitAccountIsConnectedByTheLinkOfWhoMayStartTheFlow() {
        String key = user();
        String page = "/_floci/amplifygen3/git-connections?state=";
        String start = "{\"Provider\":\"GITHUB\",\"RedirectUrl\":"
                + "\"https://us-east-1.console.aws.amazon.com/amplify/home\"}";

        policy(statement("Allow", "amplifygen3:ListGitConnections", "*"));
        gen3(key).when().get("/git-connections/connections").then().statusCode(200);
        refused(gen3(key).body(start).when().post("/git-connections/authorization/start").then());

        policy(statement("Allow", "amplifygen3:StartAuthorizationFlow", "*"));
        refused(gen3(key).when().get("/git-connections/connections").then());
        String link = gen3(key).body(start).when().post("/git-connections/authorization/start").then().statusCode(200)
                .extract().path("GitProviderAuthorizationUrl");
        given().port(endpoint.getPort()).when().get(link.substring(link.indexOf(page))).then().statusCode(200);
        given().port(endpoint.getPort()).when().get(page + "another").then().statusCode(400);
        given().port(endpoint.getPort()).formParam("token", "secret").when().post(page + "another").then()
                .statusCode(400);
    }

    /** A Git provider has no AWS credentials, so its delivery gets as far as the check of the webhook's secret. */
    @Test
    void aDeliveryIsUnsignedAndAcceptingAForkNeedsTheRightOnItsEnvironment() {
        given().port(endpoint.getPort()).contentType("application/json").body("{}").when()
                .post("/_floci/amplifygen3/git-webhooks?t=none").then().statusCode(404)
                .body("message", equalTo("Webhook not found"));

        String app = app("dev");
        String key = user();
        String path = "/apps/" + app + "/fork-pr-authorizations";
        String commit = "{\"EnvironmentName\":\"preview\",\"CommitSha\":\"" + "a".repeat(40) + "\"}";
        String action = "amplifygen3:AcceptForkPullRequestDeployment";

        policy(statement("Allow", action, ARNS + app + "/environment/production"));
        refused(gen3(key).body(commit).when().post(path).then());

        policy(statement("Allow", action, ARNS + app + "/environment/preview"));
        gen3(key).body(commit).when().post(path).then().statusCode(404)
                .header("x-amzn-errortype", startsWith("ResourceNotFoundException"));
    }

    /** "A signed service_role request from an identity that has no amplifygen3:Connect permission on the branch". */
    @Test
    void aSignedRequestToABackendNeedsThePermissionToConnectToItsBranch() {
        Gen3Branch branch = branch(ACCOUNT);
        String key = user();

        policy(statement("Allow", "amplifygen3:GetBranch", "*") + ","
                + statement("Allow", "amplifygen3:Connect", branch.arn() + "-2"));
        forbidden(signed(branch, key));
        policy(statement("Allow", "amplifygen3:Connect", branch.arn()));
        connected(signed(branch, key));
        policy(statement("Allow", "*", "*") + "," + statement("Deny", "amplifygen3:Connect", branch.arn()));
        forbidden(signed(branch, key));

        connected(signed(branch, ACCOUNT));
        connected(backend(branch).header("apikey", "publishable"));
        backend(branch).when().get("/nothing").then().statusCode(401).body("code", equalTo("invalid_credential"));
    }

    @Test
    void aSignedRequestToABackendNeedsAKeyThatIamKnows() {
        Gen3Branch branch = branch("000000000000");

        forbidden(signed(branch, uniqueName("nobody")));
        connected(signed(branch, "test"));
    }

    private Gen3Branch branch(String account) {
        String id = uniqueName("gen3-");
        Gen3Branch branch = new Gen3Branch(account, "us-east-1", "shop", "preview", id,
                "arn:aws:amplifygen3:us-east-1:" + account + ":app/shop/environment/preview/branch/" + id, id, id, 0,
                Gen3Branch.READY, null, List.of(new Gen3Branch.Key("1", "publishable", Gen3Branch.Key.ACTIVE, 0, 0)),
                null, null, null, null);
        RequestScopes.runAs(account, "us-east-1", () -> branches.put(branch));
        cleanup.register(() -> RequestScopes.runAs(account, "us-east-1", () -> branches.delete(branch)));
        return branch;
    }

    private RequestSpecification backend(Gen3Branch branch) {
        return given().port(endpoint.getPort()).header("Host", branch.id() + ".amplify-backend.localhost.floci.io");
    }

    private RequestSpecification signed(Gen3Branch branch, String accessKeyId) {
        return backend(branch).header("Authorization", auth(accessKeyId, "amplifygen3"));
    }

    /** The backend has nothing at the path, which it says only to who may ask. */
    private static void connected(RequestSpecification request) {
        request.when().get("/nothing").then().statusCode(404).body("code", equalTo("NOT_FOUND"));
    }

    private static void forbidden(RequestSpecification request) {
        request.when().get("/nothing").then().statusCode(403).body("code", equalTo("FORBIDDEN"))
                .body("message", equalTo("Forbidden"));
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
