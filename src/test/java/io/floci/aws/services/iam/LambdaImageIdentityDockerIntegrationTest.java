package io.floci.aws.services.iam;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.PushResponseItem;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.IamTestPolicies.LAMBDA_TRUST_POLICY;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A function from an image in Floci's ECR, with a real container: it runs, and is identified by, the image its tag named at the last deployment. */
@QuarkusTest
@TestProfile(LambdaImageIdentityDockerIntegrationTest.Enabled.class)
class LambdaImageIdentityDockerIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String NODEJS = "public.ecr.aws/lambda/nodejs:20";
    private static final String FUNCTIONS = "/2015-03-31/functions";

    private final String name = "image-identity-" + UUID.randomUUID().toString().substring(0, 8);
    private final String uri = ACCOUNT + ".dkr.ecr.us-east-1.amazonaws.com/" + name + ":latest";
    private final List<String> images = new ArrayList<>();

    @Inject
    DockerClient docker;
    @Inject
    IamService iam;
    @Inject
    EcrRegistryManager registry;
    @TempDir
    Path files;

    public static class Enabled implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(SidecarContainersProfile.containerOverrides());
            overrides.putAll(DerivedSigningKeyIntegrationTest.enabledOverrides());
            overrides.put("floci.services.iam.lambda-identity-verification-enabled", "true");
            overrides.put("floci.services.lambda.ephemeral", "false");
            return overrides;
        }
    }

    @BeforeEach
    void createTheRepositoryAndTheRole() {
        Assumptions.assumeTrue(DockerAvailability.answers(docker), "Docker daemon must be available");
        SidecarContainersProfile.requireDocker();
        ecr("CreateRepository", "{\"repositoryName\":\"" + name + "\"}");
        iam.createRole(name, "/", LAMBDA_TRUST_POLICY, null, 0, null);
        iam.putRolePolicy(name, "pull", """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Resource":"*",
                 "Action":["ecr:BatchGetImage","ecr:GetDownloadUrlForLayer"]}}""");
    }

    @AfterEach
    void deleteWhatWasMade() {
        asOwner().delete(FUNCTIONS + "/" + name);
        ecr("DeleteRepository", "{\"repositoryName\":\"" + name + "\",\"force\":true}");
        iam.deleteRolePolicy(name, "pull");
        iam.deleteRole(name);
        for (String image : images) {
            docker.removeImageCmd(image).withForce(true).exec();
        }
    }

    @Test
    void aTagThatMovesChangesNeitherWhatRunsNorItsIdentityUntilTheNextDeployment() throws Exception {
        push("first");
        String first = create();
        push("second");

        runs("first", first);

        String second = update();
        assertNotEquals(first, second);
        runs("second", second);
    }

    @Test
    void anImageThatOnlyTheDockerHostStillHasRuns() throws Exception {
        push("first");
        String first = create();
        push("second");
        ecr("BatchDeleteImage", "{\"repositoryName\":\"" + name + "\",\"imageIds\":[{\"imageDigest\":\"sha256:" + first + "\"}]}");

        runs("first", first);
    }

    /** As for a function of an earlier version, which started what the tag named, with a registry that was filled anew. */
    @Test
    void anImageThatTheRegistryNoLongerHasIsNamedAndTheTagsNewOneDoesNotRunInItsPlace() throws Exception {
        push("first");
        String first = create();
        ecr("BatchDeleteImage", "{\"repositoryName\":\"" + name + "\",\"imageIds\":[{\"imageDigest\":\"sha256:" + first + "\"}]}");
        docker.removeImageCmd(images.removeFirst()).withForce(true).exec();
        push("second");

        String said = asOwner().body("{}").post(FUNCTIONS + "/" + name + "/invocations").then().extract().asString();
        assertTrue(said.contains(name + "@sha256:" + first), said);

        String second = update();
        assertNotEquals(first, second);
        runs("second", second);
    }

    private String create() {
        return hex(asOwner().body("""
                {"FunctionName": "%s", "PackageType": "Image", "Code": {"ImageUri": "%s"}, "Timeout": 60,
                 "Role": "arn:aws:iam::%s:role/%s"}""".formatted(name, uri, ACCOUNT, name)).post(FUNCTIONS).then()
                .statusCode(201).extract().path("CodeSha256"));
    }

    private String update() {
        return hex(asOwner().body("{\"ImageUri\": \"" + uri + "\"}").put(FUNCTIONS + "/" + name + "/code").then()
                .statusCode(200).extract().path("CodeSha256"));
    }

    private static RequestSpecification asOwner() {
        return given().filter(AwsRequestSigner.signedAs(ACCOUNT, "test", "lambda")).contentType("application/json");
    }

    private static String hex(String digest) {
        assertTrue(digest.matches("[0-9a-f]{64}"), digest);
        return digest;
    }

    /** Invokes the function and has Floci verify the credentials that its container was given. */
    private void runs(String build, String digest) throws Exception {
        JsonPath said = asOwner().body("{}")
                .post(FUNCTIONS + "/" + name + "/invocations").then().statusCode(200).extract().jsonPath();
        assertEquals(build, said.getString("build"), said.prettify());
        String container = given().contentType("application/json")
                .body(LambdaIssuedIdentityIntegrationTest.proof(new SessionCreds(
                        said.getString("key"), said.getString("secret"), said.getString("token")), Instant.now()))
                .post("/_floci/lambda/issued-identities/verify").then().statusCode(200)
                .body("kind", equalTo("LAMBDA_EXECUTION")).body("lambda.codeSha256", equalTo(digest))
                .extract().path("lambda.containerId");
        assertTrue(docker.inspectContainerCmd(container).exec().getState().getRunning());
    }

    /** Pushes an image under the function's tag whose handler answers {@code build} and its own credentials. */
    private void push(String build) throws Exception {
        Path handler = Files.writeString(files.resolve("index.js"), """
                exports.handler = async () => ({build: '%s', key: process.env.AWS_ACCESS_KEY_ID,
                  secret: process.env.AWS_SECRET_ACCESS_KEY, token: process.env.AWS_SESSION_TOKEN});
                """.formatted(build));
        docker.pullImageCmd(NODEJS).exec(new PullImageResultCallback()).awaitCompletion(5, TimeUnit.MINUTES);
        String container = docker.createContainerCmd(NODEJS).withCmd("index.handler").exec().getId();
        try {
            docker.copyArchiveToContainerCmd(container).withHostResource(handler.toString()).withRemotePath("/var/task").exec();
            String repository = registry.rewriteImageUri(uri).replaceFirst(":latest$", "");
            images.add(docker.commitCmd(container).withRepository(repository).withTag("latest").exec());
            AtomicReference<String> failed = new AtomicReference<>();
            assertTrue(docker.pushImageCmd(repository).withTag("latest").withAuthConfig(login(repository)).exec(new ResultCallback.Adapter<PushResponseItem>() {
                @Override
                public void onNext(PushResponseItem item) {
                    if (item.isErrorIndicated()) {
                        failed.set(String.valueOf(item.getErrorDetail()));
                    }
                }
            }).awaitCompletion(5, TimeUnit.MINUTES));
            assertNull(failed.get());
        } finally {
            docker.removeContainerCmd(container).withForce(true).exec();
        }
    }

    private static AuthConfig login(String repository) {
        String token = ecr("GetAuthorizationToken", "{}").path("authorizationData[0].authorizationToken");
        String[] login = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8).split(":", 2);
        return new AuthConfig().withUsername(login[0]).withPassword(login[1])
                .withRegistryAddress(repository.substring(0, repository.indexOf('/')));
    }

    private static ExtractableResponse<Response> ecr(String action, String body) {
        return given().filter(AwsRequestSigner.signedAs(ACCOUNT, "test", "ecr"))
                .header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921." + action)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then().statusCode(200).extract();
    }
}
