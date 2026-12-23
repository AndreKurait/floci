package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectSource;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The projects, roles and source objects of the tests of who may have a build read its source from S3. */
abstract class CodeBuildS3SourceTestSupport {

    static final String REGION = "us-east-1";
    static final String SOURCE_KEY = "sources/source.zip";
    static final String BUILDSPEC = """
            version: 0.2
            phases:
              build:
                commands:
                  - echo built
            """;
    static final String CODEBUILD_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
             "Principal":{"Service":"codebuild.amazonaws.com"}}]}
            """;

    @TestHTTPResource
    URI baseUri;

    @Inject
    S3Service s3Service;

    @Inject
    CodeBuildS3Access s3Access;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TempDir
    Path workspace;

    CodeBuildRunner runner;
    Build build;

    /** The directory the source of the last read went to: each read has one of its own. */
    Path sourceDirectory;

    @BeforeEach
    void setUpRunner() {
        runner = new CodeBuildRunner(null, null, null, null, null, s3Service, null, null, null, null, null, null,
                null, null, null, null, s3Access);
        build = new Build();
        build.setId("p:1");
        build.setBuildNumber(1L);
        build.setPhases(new ArrayList<>());
    }

    /** A zip holding {@code buildspec.yml} and {@code data.txt}, the file a build's commands would use. */
    static byte[] source() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            Map<String, String> files = Map.of("buildspec.yml", BUILDSPEC, "data.txt", "payload");
            for (Map.Entry<String, String> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return bytes.toByteArray();
    }

    /** A bucket of {@code account} holding {@link #source()}, encrypted under {@code kmsKey} unless that is null. */
    String bucketHoldingSource(String account, String kmsKey) {
        String bucket = client().bucket(account, REGION, "cb-source-");
        RequestSpecification request = given().port(baseUri.getPort())
                .header("Authorization", auth(account, "s3")).contentType("application/zip");
        if (kmsKey != null) {
            request = request.header("x-amz-server-side-encryption", "aws:kms")
                    .header("x-amz-server-side-encryption-aws-kms-key-id", kmsKey);
        }
        request.body(source()).put("/" + bucket + "/" + SOURCE_KEY).then().statusCode(200);
        return bucket;
    }

    String role(String account, String trust, String policy) {
        return client().role(account, "cb-", trust, policy);
    }

    /** A project of {@code account} building from the object of {@code bucket}, with the buildspec in the project. */
    Project project(String account, String role, String bucket) {
        ProjectSource source = new ProjectSource();
        source.setType("S3");
        source.setLocation(bucket + "/" + SOURCE_KEY);
        source.setBuildspec(BUILDSPEC);
        Project project = new Project();
        project.setName("p");
        project.setArn("arn:aws:codebuild:" + REGION + ":" + account + ":project/p");
        project.setServiceRole(role);
        project.setSource(source);
        return project;
    }

    /** The buildspec of a build of {@code project}, whose source is read into {@link #sourceDirectory}. */
    String read(Project project) throws IOException {
        sourceDirectory = Files.createTempDirectory(workspace, "source");
        return runner.resolveAndAcquireSource(REGION, build, project, null, sourceDirectory);
    }

    /** Asserts the source of {@code project} is refused for {@code reason}, and nothing of it reaches the workspace. */
    void assertRefused(Project project, String reason) {
        AwsException refused = assertThrows(AwsException.class, () -> read(project));

        assertTrue(CodeBuildS3Access.isRefusal(refused), refused.getErrorCode());
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
        assertEquals(0, sourceDirectory.toFile().list().length, "the workspace holds the source of a refused read");
    }

    /** Asserts the source of {@code project} is read: its buildspec is returned, and its files are in the workspace. */
    void assertRead(Project project) throws IOException {
        assertEquals(BUILDSPEC, read(project));
        assertEquals("payload", Files.readString(sourceDirectory.resolve("data.txt")));
    }

    StepFunctionsTestClient client() {
        return new StepFunctionsTestClient(baseUri.getPort(), cleanup);
    }
}
