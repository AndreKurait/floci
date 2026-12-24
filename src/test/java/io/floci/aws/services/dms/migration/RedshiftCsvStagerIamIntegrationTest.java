package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.RedshiftCsvStager.StagedTable;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Under IAM enforcement a full load to Redshift is staged in S3 as the endpoint's {@code ServiceAccessRoleArn}. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftCsvStagerIamIntegrationTest {

    private static final String ACCOUNT = "571092846312";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"dms.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final SourceTable ORDERS = new SourceTable(new TableName("public", "orders"), false, 0,
            List.of(new SourceColumn("id", "int4", DmsDataType.of(Name.INT4), false, 1)));

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI baseUri;

    @Inject
    RedshiftCsvStager stager;

    @Test
    void aBucketWithAKeyIsStagedToOnlyByARoleThatMayUseTheKey() throws Exception {
        int port = baseUri.getPort();
        String name = uniqueName("dms-stage-");
        EnforcementFixtures.createBucket(cleanup, port, auth(ACCOUNT, "s3"), name);
        String key = EnforcementFixtures.createKmsKeyNamed(port, auth(ACCOUNT, "kms"), "alias/" + name);
        given().port(port).header("Authorization", auth(ACCOUNT, "s3")).queryParam("encryption", "")
                .body("<ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>"
                        + "<SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>" + key + "</KMSMasterKeyID>"
                        + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>")
                .put("/" + name).then().statusCode(200);
        String writes = statement("Allow", "s3:PutObject", "arn:aws:s3:::" + name + "/*");
        String role = EnforcementFixtures.createRole(cleanup, port, ACCOUNT, "/", name, TRUST, policyOf(writes));

        AwsException refused = assertThrows(AwsException.class, () -> stage(name, role, null));
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("kms:GenerateDataKey"), refused.getMessage());

        query(port, auth(ACCOUNT, "iam"), "PutRolePolicy", "RoleName", name, "PolicyName", "p", "PolicyDocument",
                policyOf(writes + "," + statement("Allow", "kms:GenerateDataKey", key))).statusCode(200);
        StagedTable staged = stage(name, role, null);
        given().port(port).header("Authorization", auth(ACCOUNT, "s3"))
                .get("/" + name + "/" + staged.keys().getFirst()).then().statusCode(200).body(equalTo("1\n"));
    }

    @Test
    void theKeyOfAnEndpointIsNamedInTheWriteItsRoleIsAskedFor() throws Exception {
        int port = baseUri.getPort();
        String name = uniqueName("dms-stage-");
        EnforcementFixtures.createBucket(cleanup, port, auth(ACCOUNT, "s3"), name);
        String alias = "alias/" + name;
        String key = EnforcementFixtures.createKmsKeyNamed(port, auth(ACCOUNT, "kms"), alias);
        String writes = """
                {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                 "Condition":{"StringEquals":{"s3:x-amz-server-side-encryption-aws-kms-key-id":"%s"}}}"""
                .formatted(name, key);
        String role = EnforcementFixtures.createRole(cleanup, port, ACCOUNT, "/", name, TRUST, policyOf(writes));

        // Without the endpoint's key the write is not the one the role may make.
        assertThrows(IllegalStateException.class, () -> stage(name, role, null));
        AwsException refused = assertThrows(AwsException.class, () -> stage(name, role, alias));
        assertTrue(refused.getMessage().contains("kms:GenerateDataKey"), refused.getMessage());

        query(port, auth(ACCOUNT, "iam"), "PutRolePolicy", "RoleName", name, "PolicyName", "p", "PolicyDocument",
                policyOf(writes + "," + statement("Allow", "kms:GenerateDataKey", key))).statusCode(200);
        StagedTable staged = stage(name, role, alias);
        given().port(port).header("Authorization", auth(ACCOUNT, "s3"))
                .get("/" + name + "/" + staged.keys().getFirst()).then().statusCode(200)
                .header("x-amz-server-side-encryption-aws-kms-key-id", equalTo(key)).body(equalTo("1\n"));
    }

    private StagedTable stage(String bucket, String role, String kmsKey) throws Exception {
        RedshiftEndpointOptions options = new RedshiftEndpointOptions(bucket, null,
                RedshiftEndpointOptions.DEFAULT_MAX_FILE_SIZE_KB * 1024, false, role,
                kmsKey == null ? null : "aws:kms", kmsKey, false, false, false, false, null, null, null);
        // A task runs in its account, as DmsTaskRunner runs one.
        return RequestScopes.callAsChecked(ACCOUNT, "us-east-1", () -> stager.stage(ACCOUNT, "us-east-1",
                "arn:aws:dms:us-east-1:" + ACCOUNT + ":task:STAGE", "run", ORDERS, options, out -> {
                    out.write("1\n".getBytes(StandardCharsets.UTF_8));
                    return 1L;
                }, () -> false));
    }
}
