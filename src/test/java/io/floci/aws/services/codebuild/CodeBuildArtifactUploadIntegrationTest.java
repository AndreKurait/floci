package io.floci.aws.services.codebuild;

import io.floci.aws.services.codebuild.BuildspecParser.ParsedArtifacts;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The artifacts of a build are written to the artifact bucket of the project's own account, as the build's service
 * role, by the build's own thread, which carries no request.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeBuildArtifactUploadIntegrationTest {
    private static final String ACCOUNT = "418273645092";
    private static final String REGION = "us-east-1";
    private static final String CODEBUILD_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
             "Principal":{"Service":"codebuild.amazonaws.com"}}]}
            """;

    @TestHTTPResource
    URI baseUri;

    @Inject
    S3Service s3Service;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TempDir
    Path workspace;

    private CodeBuildRunner runner;
    private String bucket;
    private String role;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws IOException {
        runner = new CodeBuildRunner(null, null, null, null, null, s3Service, null, null, null, null, null, null,
                null, null);
        bucket = client().bucket(ACCOUNT, REGION, "cb-artifacts-");
        role = client().role(ACCOUNT, "cb-", CODEBUILD_TRUST, allow("arn:aws:s3:::" + bucket + "/*", "s3:PutObject"));
        Files.writeString(workspace.resolve("out.txt"), "out");
    }

    @Test
    void anArtifactIsWrittenToTheBucketOfTheProjectsAccount() throws IOException {
        upload(project(ACCOUNT));

        Response stored = object("out.txt");
        assertEquals(200, stored.statusCode(), stored.asString());
        assertEquals("out", stored.asString());
    }

    private void upload(Project project) throws IOException {
        ParsedArtifacts artifacts = BuildspecParser.parse("""
                version: 0.2
                artifacts:
                  files:
                    - out.txt
                """).artifacts();
        Build build = new Build();
        build.setId("p:1");
        build.setBuildNumber(1L);
        build.setPhases(new ArrayList<>());
        runner.uploadArtifacts(REGION, build, project, artifacts, workspace);
    }

    private Project project(String account) {
        ProjectArtifacts artifacts = new ProjectArtifacts();
        artifacts.setType("S3");
        artifacts.setLocation(bucket);
        artifacts.setPackaging("NONE");
        Project project = new Project();
        project.setName("p");
        project.setArn("arn:aws:codebuild:" + REGION + ":" + account + ":project/p");
        project.setServiceRole(role);
        project.setArtifacts(artifacts);
        return project;
    }

    private Response object(String key) {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"))
                .urlEncodingEnabled(false).get("/" + bucket + "/" + key);
    }

    private StepFunctionsTestClient client() {
        return new StepFunctionsTestClient(baseUri.getPort(), cleanup);
    }
}
