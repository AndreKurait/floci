package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsException;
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
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The artifacts of a build are written to the artifact bucket of the project's own account, by the build's own thread,
 * which carries no request, and encrypted under the build's key as its service role. AWS asks the key of the role: "The
 * CodeBuild service role associated with the build project requires access to a KMS key in order to encrypt its build
 * output artifacts" (AWS CodeBuild User Guide, "Data protection in AWS CodeBuild"), and the role's permissions on it
 * are {@code kms:Encrypt}, {@code kms:Decrypt}, {@code kms:ReEncrypt*}, {@code kms:GenerateDataKey*} and
 * {@code kms:DescribeKey} ("Create a customer managed key to encrypt build output artifacts"). A bucket that encrypts by
 * default under a key asks the role for that key too, when the build names none.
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

    @Inject
    CodeBuildS3Access s3Access;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TempDir
    Path workspace;

    private CodeBuildRunner runner;
    private Build build;
    private String bucket;
    private String role;
    private String kmsKey;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws IOException {
        runner = new CodeBuildRunner(null, null, null, null, null, s3Service, null, null, null, null, null, null,
                null, null, null, null, s3Access);
        bucket = client().bucket(ACCOUNT, REGION, "cb-artifacts-");
        kmsKey = client().customerManagedKey(ACCOUNT);
        role = client().role(ACCOUNT, "cb-", CODEBUILD_TRUST, allow("arn:aws:s3:::" + bucket + "/*", "s3:PutObject"));
        Files.writeString(workspace.resolve("out.txt"), "out");
        build = new Build();
        build.setId("p:1");
        build.setBuildNumber(1L);
        build.setPhases(new ArrayList<>());
    }

    @Test
    void anArtifactIsWrittenToTheBucketOfTheProjectsAccount() throws IOException {
        upload(project(ACCOUNT));

        Response stored = object("out.txt");
        assertEquals(200, stored.statusCode(), stored.asString());
        assertEquals("out", stored.asString());
    }

    @Test
    void anArtifactIsEncryptedUnderTheProjectsKeyWhenTheServiceRoleMayUseIt() throws IOException {
        Project project = project(ACCOUNT);
        project.setEncryptionKey(kmsKey);
        project.setServiceRole(roleWithTheKey());

        upload(project);

        Response stored = object("out.txt");
        assertEquals(200, stored.statusCode(), stored.asString());
        assertEquals("out", stored.asString());
        assertEquals("aws:kms", stored.header("x-amz-server-side-encryption"));
        assertEquals(kmsKey, stored.header("x-amz-server-side-encryption-aws-kms-key-id"));
    }

    @Test
    void aServiceRoleThatMayNotGenerateADataKeyOnTheKeyWritesNothing() {
        Project project = project(ACCOUNT);
        project.setEncryptionKey(kmsKey);

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("kms:GenerateDataKey") && refused.getMessage().contains(kmsKey),
                refused.getMessage());
        assertEquals(404, object("out.txt").statusCode());
    }

    // Catches: a build with no key of its own writing to a bucket that encrypts by default with a key the role may not
    // use, the key asked of no one because the write had no caller.
    @Test
    void aBucketsDefaultKeyTheServiceRoleMayNotUseWritesNothing() {
        encryptByDefaultUnder(kmsKey);
        Project project = project(ACCOUNT);

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("kms:GenerateDataKey") && refused.getMessage().contains(kmsKey),
                refused.getMessage());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void aBucketsDefaultKeyTheServiceRoleMayUseEncryptsTheArtifact() throws IOException {
        encryptByDefaultUnder(kmsKey);
        Project project = project(ACCOUNT);
        project.setServiceRole(roleWithTheKey());

        upload(project);

        Response stored = object("out.txt");
        assertEquals(200, stored.statusCode(), stored.asString());
        assertEquals("out", stored.asString());
        assertEquals("aws:kms", stored.header("x-amz-server-side-encryption"));
        assertEquals(kmsKey, stored.header("x-amz-server-side-encryption-aws-kms-key-id"));
    }

    @Test
    void aServiceRoleThatMayNotPutAnObjectWritesNothing() {
        Project project = project(ACCOUNT);
        project.setServiceRole(client().role(ACCOUNT, "cb-", CODEBUILD_TRUST,
                allow("arn:aws:s3:::" + bucket + "/*", "s3:GetObject")));

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("s3:PutObject"), refused.getMessage());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void aServiceRoleThatMayPutOnlyInAnotherBucketWritesNothing() {
        Project project = project(ACCOUNT);
        project.setServiceRole(client().role(ACCOUNT, "cb-", CODEBUILD_TRUST,
                allow("arn:aws:s3:::" + client().bucket(ACCOUNT, REGION, "cb-other-") + "/*", "s3:PutObject")));

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void aServiceRoleThatIsDeniedPutObjectWritesNothing() {
        Project project = project(ACCOUNT);
        project.setServiceRole(client().role(ACCOUNT, "cb-", CODEBUILD_TRUST, policy(List.of(
                Map.of("Effect", "Allow", "Action", "s3:*", "Resource", "arn:aws:s3:::" + bucket + "/*"),
                Map.of("Effect", "Deny", "Action", "s3:PutObject", "Resource", "arn:aws:s3:::" + bucket + "/*")))));

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void theEncryptionTheUploadNamesIsWhatARolesConditionsAreDecidedOn() throws IOException {
        Project encrypted = project(ACCOUNT);
        encrypted.setEncryptionKey(kmsKey);
        encrypted.setServiceRole(roleWritingOnlyUnder(kmsKey));

        upload(encrypted);

        assertEquals(200, object("out.txt").statusCode());

        Project other = project(ACCOUNT);
        String otherKey = client().customerManagedKey(ACCOUNT);
        other.setEncryptionKey(otherKey);
        other.setServiceRole(roleWritingOnlyUnder(kmsKey));

        AwsException refused = assertThrows(AwsException.class, () -> upload(other));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("s3:PutObject"), refused.getMessage());
    }

    @Test
    void anUnencryptedUploadIsRefusedToARoleThatMayWriteOnlyEncryptedObjects() {
        Project project = project(ACCOUNT);
        project.setServiceRole(roleWritingOnlyUnder(kmsKey));

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void aKeyThatIsDisabledWritesNothing() {
        client().kms(ACCOUNT, "DisableKey", Map.of("KeyId", kmsKey));
        Project project = project(ACCOUNT);
        project.setEncryptionKey(kmsKey);
        project.setServiceRole(roleWithTheKey());

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertTrue(refused.getErrorCode().contains("DisabledException"), refused.getErrorCode());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void aKeyPendingDeletionWritesNothing() {
        String doomed = client().kms(ACCOUNT, "CreateKey", Map.of()).jsonPath().getString("KeyMetadata.Arn");
        client().kms(ACCOUNT, "ScheduleKeyDeletion", Map.of("KeyId", doomed, "PendingWindowInDays", 7));
        Project project = project(ACCOUNT);
        project.setEncryptionKey(doomed);
        project.setServiceRole(roleWithTheKey(doomed));

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertTrue(refused.getErrorCode().contains("KMSInvalidStateException"), refused.getErrorCode());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void aKeyThatDoesNotExistWritesNothing() {
        Project project = project(ACCOUNT);
        project.setEncryptionKey("arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/0a1b2c3d-1111-2222-3333-444455556666");
        project.setServiceRole(roleWithTheKey());

        AwsException refused = assertThrows(AwsException.class, () -> upload(project));

        assertTrue(refused.getErrorCode().contains("NotFoundException"), refused.getErrorCode());
        assertEquals(404, object("out.txt").statusCode());
    }

    @Test
    void theKeyTheBuildStartedWithIsUsedWhenTheProjectsKeyHasChangedSince() throws IOException {
        Project project = project(ACCOUNT);
        project.setEncryptionKey(client().customerManagedKey(ACCOUNT));
        project.setServiceRole(roleWithTheKey());
        build.setEncryptionKey(kmsKey);
        build.setServiceRole(project.getServiceRole());

        upload(project);

        assertEquals(kmsKey, object("out.txt").header("x-amz-server-side-encryption-aws-kms-key-id"));
    }

    @Test
    void anArtifactOfAProjectWithEncryptionDisabledIsStoredWithoutTheKey() throws IOException {
        Project project = project(ACCOUNT);
        project.setEncryptionKey(kmsKey);
        project.getArtifacts().setEncryptionDisabled(true);

        upload(project);

        Response stored = object("out.txt");
        assertEquals(200, stored.statusCode(), stored.asString());
        assertNotEquals("aws:kms", stored.header("x-amz-server-side-encryption"));
    }

    /**
     * A role that may put objects and generate a data key under any key, and is denied a put that does not name the
     * key {@code required} for its encryption, as a bucket's owner asks of those who write to it.
     */
    private String roleWritingOnlyUnder(String required) {
        List<Map<String, Object>> statements = new ArrayList<>();
        String objects = "arn:aws:s3:::" + bucket + "/*";
        statements.add(Map.of("Effect", "Allow", "Action", "s3:PutObject", "Resource", objects));
        statements.add(Map.of("Effect", "Allow", "Action", "kms:GenerateDataKey", "Resource", "*"));
        statements.add(Map.of("Effect", "Deny", "Action", "s3:PutObject", "Resource", objects,
                "Condition", Map.of("StringNotEquals", Map.of("s3:x-amz-server-side-encryption-aws-kms-key-id",
                        required))));
        return client().role(ACCOUNT, "cb-", CODEBUILD_TRUST, policy(statements));
    }

    private String roleWithTheKey() {
        return roleWithTheKey(kmsKey);
    }

    private String roleWithTheKey(String key) {
        return client().role(ACCOUNT, "cb-", CODEBUILD_TRUST, policy(List.of(
                Map.of("Effect", "Allow", "Action", "s3:PutObject", "Resource", "arn:aws:s3:::" + bucket + "/*"),
                Map.of("Effect", "Allow", "Action", "kms:GenerateDataKey", "Resource", key))));
    }

    /** Has the bucket encrypt the objects that name no key under {@code key}, as PutBucketEncryption sets it. */
    private void encryptByDefaultUnder(String key) {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3")).queryParam("encryption", "")
                .body("<ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>"
                        + "<SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>" + key + "</KMSMasterKeyID>"
                        + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>")
                .put("/" + bucket).then().statusCode(200);
    }

    private void upload(Project project) throws IOException {
        ParsedArtifacts artifacts = BuildspecParser.parse("""
                version: 0.2
                artifacts:
                  files:
                    - out.txt
                """).artifacts();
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
