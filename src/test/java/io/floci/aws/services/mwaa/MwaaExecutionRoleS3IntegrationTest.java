package io.floci.aws.services.mwaa;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.mwaa.model.DagFile;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement an environment's DAGs and files are read from S3 as its execution role, which has to trust
 * Amazon MWAA for the environment and to allow the listing and each object.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MwaaExecutionRoleS3IntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final byte[] DAG = "from airflow import DAG\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] REQUIREMENTS = "requests\n".getBytes(StandardCharsets.UTF_8);
    private static final DagFile FILE = new DagFile(null, "hello.py");

    @InjectMock
    MwaaEnvironmentManager environmentManager;

    @Inject
    MwaaService mwaa;

    @Inject
    IamService iam;

    @Inject
    S3Service s3;

    private final String name = "mwaa-role-" + System.nanoTime();
    private final String bucketArn = "arn:aws:s3:::" + name;
    private final String environmentArn = "arn:aws:airflow:" + REGION + ":" + ACCOUNT + ":environment/" + name;

    @BeforeEach
    void setUp() {
        s3.createBucket(name, REGION);
        s3.putObject(name, "dags/hello.py", DAG, "text/plain", Map.of());
        s3.putObject(name, "requirements.txt", REQUIREMENTS, "text/plain", Map.of());
        iam.createRole(name, "/", trust("airflow-env.amazonaws.com", environmentArn), null, 0, null);
        allow(bucketArn + "/none");
        given().header("Authorization", auth("test", REGION, "airflow")).contentType("application/json")
                .body("""
                        {"ExecutionRoleArn":"arn:aws:iam::%s:role/%s","SourceBucketArn":"%s","DagS3Path":"dags",
                         "RequirementsS3Path":"requirements.txt","NetworkConfiguration":
                         {"SubnetIds":["subnet-1","subnet-2"],"SecurityGroupIds":["sg-1"]}}"""
                        .formatted(ACCOUNT, name, bucketArn))
                .when().put("/environments/" + name).then().statusCode(200);
    }

    @AfterEach
    void cleanUp() {
        given().header("Authorization", auth("test", REGION, "airflow"))
                .when().delete("/environments/" + name).then().statusCode(200);
        iam.deleteRolePolicy(name, "Files");
        iam.deleteRole(name);
    }

    @Test
    void dagsAreReadOnlyByARoleAllowedToListTheBucketAndReadThem() {
        allow(bucketArn + "/*");
        assertNoDagIsCopied();

        allow(bucketArn);
        assertNoDagIsCopied();

        allow(bucketArn, bucketArn + "/dags/*");
        mwaa.syncDagsOfAvailableEnvironments();
        verify(environmentManager).copyDagFile(own(), eq(FILE), eq(DAG));
    }

    @Test
    void theRequirementsAreReadOnlyByARoleAllowedToReadThem() {
        allow(bucketArn, bucketArn + "/dags/*");
        mwaa.syncDagsOfAvailableEnvironments();
        verify(environmentManager, after(200).never()).installRequirements(own(), any());

        allow(bucketArn, bucketArn + "/requirements.txt");
        mwaa.syncDagsOfAvailableEnvironments();
        verify(environmentManager, timeout(5000)).installRequirements(own(), eq(REQUIREMENTS));
    }

    @Test
    void aRoleThatDoesNotTrustAmazonMwaaForTheEnvironmentReadsNothing() {
        allow("*");

        iam.updateAssumeRolePolicy(name, trust("airflow-env.amazonaws.com", environmentArn + "-other"));
        assertNoDagIsCopied();

        iam.updateAssumeRolePolicy(name, trust("lambda.amazonaws.com", environmentArn));
        assertNoDagIsCopied();
    }

    private void assertNoDagIsCopied() {
        mwaa.syncDagsOfAvailableEnvironments();
        verify(environmentManager, never()).copyDagFile(own(), any(), any());
    }

    private Environment own() {
        return argThat(environment -> environment != null && name.equals(environment.getName()));
    }

    private void allow(String... resources) {
        iam.putRolePolicy(name, "Files", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":["%s"]}]}"""
                .formatted(String.join("\",\"", resources)));
    }

    private static String trust(String service, String source) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                 "Action":"sts:AssumeRole","Condition":{"ArnLike":{"aws:SourceArn":"%s"},
                 "StringEquals":{"aws:SourceAccount":"%s"}}}]}""".formatted(service, source, ACCOUNT);
    }
}
