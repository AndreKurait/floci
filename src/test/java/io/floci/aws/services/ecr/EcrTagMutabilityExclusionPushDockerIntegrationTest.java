package io.floci.aws.services.ecr;

import io.floci.aws.core.common.Digests;
import io.floci.aws.testing.ClientAnswers;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.Json;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tag is written again, or refused, as the repository's exclusion mode says, through {@code PutImage} and through
 * the registry data plane a {@code docker push} reaches, against the real registry. The texts and the matching are
 * what ECR answers (measured): a {@code WILDCARD} filter matches the whole tag, case-sensitively, {@code *} standing
 * for any run of characters, empty included; a tag the mode guards answers {@code ImageTagAlreadyExistsException}
 * when replaced, and the same manifest under its tag {@code ImageAlreadyExistsException} in every mode.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class EcrTagMutabilityExclusionPushDockerIntegrationTest {

    private static final String CT = "application/x-amz-json-1.1";
    private static final String PREFIX = "AmazonEC2ContainerRegistry_V20150921.";
    private static final String DOCKER_MANIFEST = "application/vnd.docker.distribution.manifest.v2+json";
    private static final String ACCOUNT = "000000000000";
    private static final byte[] CONFIG = "{\"architecture\":\"amd64\",\"os\":\"linux\"}".getBytes(StandardCharsets.UTF_8);
    private static final String CONFIG_DIGEST = "sha256:" + Digests.sha256Hex(CONFIG);

    private final String repo = "excl-push/" + UUID.randomUUID().toString().substring(0, 8);

    @Inject
    Vertx vertx;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.ecr.registry-image");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteTheRepository() {
        call("DeleteRepository", "{\"repositoryName\":\"" + repo + "\",\"force\":true}");
    }

    @Test
    void immutableWithExclusionRefusesEveryTagNoFilterMatches() throws Exception {
        createRepository("IMMUTABLE_WITH_EXCLUSION", "dev-*", "a*z");
        uploadConfig();

        // The first write of any tag is taken.
        for (String tag : new String[] {"v1", "dev-1", "dev-", "az", "abz", "xdev-1", "DEV-1", "abzq"}) {
            call("PutImage", putImage(manifest(1), tag)).statusCode(200);
        }
        // A tag a filter matches is replaced freely: the whole tag matches, and * may match nothing.
        for (String tag : new String[] {"dev-1", "dev-", "az", "abz"}) {
            call("PutImage", putImage(manifest(2), tag)).statusCode(200)
                    .body("image.imageId.imageDigest", equalTo(digest(manifest(2))));
        }
        // Every other tag is guarded, the matching being anchored and case-sensitive.
        for (String tag : new String[] {"v1", "xdev-1", "DEV-1", "abzq"}) {
            refused(call("PutImage", putImage(manifest(2), tag)), tag);
        }
        // The same manifest under its tag is "already exists", whatever guards the tag.
        for (String tag : new String[] {"v1", "dev-1"}) {
            call("PutImage", putImage(manifest(tag.equals("v1") ? 1 : 2), tag)).statusCode(400)
                    .body("__type", equalTo("ImageAlreadyExistsException"))
                    .body("message", equalTo("Image with digest '" + digest(manifest(tag.equals("v1") ? 1 : 2))
                            + "' and tag '" + tag + "' already exists in the repository with name '" + repo
                            + "' in registry with id '" + ACCOUNT + "'"));
        }

        // The data plane a docker push reaches holds the same line.
        assertEquals(201, registryPut("dev-1", manifest(3)));
        assertEquals(400, registryPut("v1", manifest(3)));
        assertEquals(201, registryPut("fresh", manifest(3)));

        // The mode in force when a tag is written again decides, not the one it was first written under.
        call("PutImageTagMutability", "{\"repositoryName\":\"" + repo + "\",\"imageTagMutability\":"
                + "\"MUTABLE_WITH_EXCLUSION\",\"imageTagMutabilityExclusionFilters\":"
                + "[{\"filterType\":\"WILDCARD\",\"filter\":\"rel-*\"}]}").statusCode(200);
        call("PutImage", putImage(manifest(4), "v1")).statusCode(200);
    }

    @Test
    void mutableWithExclusionRefusesOnlyTheTagsAFilterMatches() throws Exception {
        createRepository("MUTABLE_WITH_EXCLUSION", "rel-*");
        uploadConfig();

        for (String tag : new String[] {"rel-1", "x-1", "REL-1"}) {
            call("PutImage", putImage(manifest(1), tag)).statusCode(200);
        }
        refused(call("PutImage", putImage(manifest(2), "rel-1")), "rel-1");
        for (String tag : new String[] {"x-1", "REL-1"}) {
            call("PutImage", putImage(manifest(2), tag)).statusCode(200);
        }
        call("PutImage", putImage(manifest(1), "rel-1")).statusCode(400)
                .body("__type", equalTo("ImageAlreadyExistsException"));

        assertEquals(400, registryPut("rel-1", manifest(3)));
        assertEquals(201, registryPut("x-1", manifest(3)));
    }

    private void refused(ValidatableResponse response, String tag) {
        response.statusCode(400)
                .body("__type", equalTo("ImageTagAlreadyExistsException"))
                .body("message", equalTo("The image tag '" + tag + "' already exists in the '" + repo
                        + "' repository and cannot be overwritten because the tag is immutable."));
    }

    private void createRepository(String mode, String... filters) {
        StringBuilder list = new StringBuilder();
        for (String filter : filters) {
            list.append(list.length() == 0 ? "" : ",")
                    .append("{\"filterType\":\"WILDCARD\",\"filter\":\"").append(filter).append("\"}");
        }
        call("CreateRepository", "{\"repositoryName\":\"" + repo + "\",\"imageTagMutability\":\"" + mode
                + "\",\"imageTagMutabilityExclusionFilters\":[" + list + "]}").statusCode(200)
                .body("repository.imageTagMutability", equalTo(mode));
    }

    private void uploadConfig() {
        String upload = call("InitiateLayerUpload", "{\"repositoryName\":\"" + repo + "\"}").statusCode(200)
                .extract().path("uploadId");
        call("UploadLayerPart", "{\"repositoryName\":\"" + repo + "\",\"uploadId\":\"" + upload
                + "\",\"partFirstByte\":0,\"partLastByte\":" + (CONFIG.length - 1) + ",\"layerPartBlob\":\""
                + Base64.getEncoder().encodeToString(CONFIG) + "\"}").statusCode(200);
        call("CompleteLayerUpload", "{\"repositoryName\":\"" + repo + "\",\"uploadId\":\"" + upload
                + "\",\"layerDigests\":[\"" + CONFIG_DIGEST + "\"]}").statusCode(200);
    }

    /** One manifest per build number: no layers, so each differs from the others by its annotation alone. */
    private static String manifest(int build) {
        return """
                {"schemaVersion":2,"mediaType":"%s",\
                "config":{"mediaType":"application/vnd.docker.container.image.v1+json","size":%d,"digest":"%s"},\
                "layers":[],"annotations":{"build":"%d"}}""".formatted(DOCKER_MANIFEST, CONFIG.length, CONFIG_DIGEST, build);
    }

    private static String digest(String manifest) {
        return "sha256:" + Digests.sha256Hex(manifest.getBytes(StandardCharsets.UTF_8));
    }

    private String putImage(String manifest, String tag) {
        return "{\"repositoryName\":\"" + repo + "\",\"imageTag\":\"" + tag + "\",\"imageManifest\":"
                + Json.encode(manifest) + "}";
    }

    /** A manifest PUT through the registry data plane, by the host name a Docker client would use. */
    private int registryPut(String tag, String manifest) throws Exception {
        int port = RestAssured.port;
        HttpClient client = vertx.createHttpClient();
        RequestOptions options = new RequestOptions()
                .setServer(SocketAddress.inetSocketAddress(port, "127.0.0.1"))
                .setHost(ACCOUNT + ".dkr.ecr.us-east-1.localhost")
                .setPort(port)
                .setMethod(HttpMethod.PUT)
                .setURI("/v2/" + repo + "/manifests/" + tag);
        return client.request(options)
                .compose(request -> ClientAnswers.answer(request.putHeader("Content-Type", DOCKER_MANIFEST),
                        Buffer.buffer(manifest), response -> response.body().map(body -> {
                            if (response.statusCode() == 400) {
                                assertTrue(body.toString().contains("TAG_INVALID"), body.toString());
                            }
                            return response.statusCode();
                        })))
                .onComplete(ignored -> client.close())
                .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private static ValidatableResponse call(String action, String body) {
        return given().header("X-Amz-Target", PREFIX + action).contentType(CT).body(body)
                .when().post("/").then();
    }
}
