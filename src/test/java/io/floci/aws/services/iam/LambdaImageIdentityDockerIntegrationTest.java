package io.floci.aws.services.iam;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.PushResponseItem;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.DockerPlatform;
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
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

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
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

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
    void aRunningFunctionKeepsItsIdentityWhenItsTagMoves() throws Exception {
        push("first");
        String first = create();
        runs("first", first);

        push("second");

        runs("first", first);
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

    /** Docker's classic image store keeps one image for a digest. Here it has the index for the other architecture first. */
    @Test
    void aFunctionStartsFromItsPlatformsOwnManifestWhereDockerHasTheIndexForAnotherPlatform() throws Exception {
        push("first");
        String architecture = DockerPlatform.daemon(docker).substring("linux/".length());
        String other = "arm64".equals(architecture) ? "amd64" : "arm64";
        String index = pushIndexOf(architecture, other);
        String pinned = registry.rewriteImageUri(uri).replaceFirst(":latest$", "@" + index);
        assertTrue(docker.pullImageCmd(pinned).withPlatform("linux/" + other).withAuthConfig(login(pinned))
                .exec(new PullImageResultCallback()).awaitCompletion(5, TimeUnit.MINUTES));
        images.add(docker.inspectImageCmd(pinned).exec().getId());
        assertEquals(index, "sha256:" + create());

        JsonPath said = answers("first");

        String container = docker.listContainersCmd().withNameFilter(List.of(name)).exec().getFirst().getId();
        InspectImageResponse runs = docker.inspectImageCmd(docker.inspectContainerCmd(container).exec().getImageId()).exec();
        boolean underTheIndex = runs.getRepoDigests().stream().anyMatch(known -> known.endsWith(index));
        verified(said).statusCode(underTheIndex ? 200 : 403);
    }

    /** Puts an index under the function's tag: the image pushed last, and one of the same layers for {@code other}. */
    private String pushIndexOf(String architecture, String other) {
        ExtractableResponse<Response> pushed = ecr("BatchGetImage",
                "{\"repositoryName\":\"" + name + "\",\"imageIds\":[{\"imageTag\":\"latest\"}]}");
        String own = pushed.path("images[0].imageManifest");
        ObjectNode second = (ObjectNode) MAPPER.readTree(own);
        byte[] config = MAPPER.writeValueAsBytes(Map.of("architecture", other, "os", "linux", "rootfs",
                Map.of("type", "layers", "diff_ids", docker.inspectImageCmd(images.getLast()).exec().getRootFS().getLayers())));
        String configDigest = "sha256:" + Digests.sha256Hex(config);
        String upload = ecr("InitiateLayerUpload", "{\"repositoryName\":\"" + name + "\"}").path("uploadId");
        ecr("UploadLayerPart", MAPPER.writeValueAsString(Map.of("repositoryName", name, "uploadId", upload,
                "partFirstByte", 0, "partLastByte", config.length - 1, "layerPartBlob", Base64.getEncoder().encodeToString(config))));
        ecr("CompleteLayerUpload", MAPPER.writeValueAsString(Map.of("repositoryName", name, "uploadId", upload,
                "layerDigests", List.of(configDigest))));
        ((ObjectNode) second.path("config")).put("digest", configDigest).put("size", config.length);
        boolean oci = own.contains("application/vnd.oci.image.manifest");
        String index = MAPPER.writeValueAsString(Map.of("schemaVersion", 2,
                "mediaType", oci ? "application/vnd.oci.image.index.v1+json" : "application/vnd.docker.distribution.manifest.list.v2+json",
                "manifests", List.of(entry(own, architecture), entry(second.toString(), other))));
        put(second.toString(), "second");
        return put(index, "latest");
    }

    private static Map<String, Object> entry(String manifest, String architecture) {
        byte[] bytes = manifest.getBytes(StandardCharsets.UTF_8);
        String mediaType = MAPPER.readTree(manifest).path("mediaType").asString("application/vnd.oci.image.manifest.v1+json");
        return Map.of("mediaType", mediaType, "size", bytes.length, "digest", "sha256:" + Digests.sha256Hex(bytes),
                "platform", Map.of("os", "linux", "architecture", architecture));
    }

    private String put(String manifest, String tag) {
        return ecr("PutImage", MAPPER.writeValueAsString(Map.of("repositoryName", name, "imageTag", tag, "imageManifest", manifest)))
                .path("image.imageId.imageDigest");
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
        String container = verified(answers(build)).statusCode(200)
                .body("kind", equalTo("LAMBDA_EXECUTION")).body("lambda.codeSha256", equalTo(digest))
                .extract().path("lambda.containerId");
        assertTrue(docker.inspectContainerCmd(container).exec().getState().getRunning());
    }

    private JsonPath answers(String build) {
        JsonPath said = asOwner().body("{}")
                .post(FUNCTIONS + "/" + name + "/invocations").then().statusCode(200).extract().jsonPath();
        assertEquals(build, said.getString("build"), said.prettify());
        return said;
    }

    private static ValidatableResponse verified(JsonPath said) throws Exception {
        return given().contentType("application/json")
                .body(LambdaIssuedIdentityIntegrationTest.proof(new SessionCreds(
                        said.getString("key"), said.getString("secret"), said.getString("token")), Instant.now()))
                .post("/_floci/lambda/issued-identities/verify").then();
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
