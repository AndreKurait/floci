package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** With IAM enforcement off, UNLOAD and COPY use a KMS key whatever their role may do. */
@QuarkusTest
class RedshiftS3KeyIntegrationTest {

    private static final String ACCOUNT = "571092846311";
    private static final String REGION = "us-east-1";

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @Inject
    KmsService kms;

    private final String name = uniqueName("redshift-key-");

    @AfterEach
    void cleanUp() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            for (S3Object object : s3.listObjects(name, "", null, 100)) {
                s3.deleteObject(name, object.getKey());
            }
            s3.deleteBucket(name);
            iam.deleteRole(name);
        });
    }

    @Test
    void anEncryptedUnloadIsReadBackByCopy() throws Exception {
        String key = RequestScopes.callAs(ACCOUNT, REGION, () -> {
            s3.createBucket(name, REGION);
            return kms.createKey("", REGION).getArn();
        });
        String role = RequestScopes.callAs(ACCOUNT, REGION, () -> iam.createRole(name, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""",
                null, 0, null).getArn());
        CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('SELECT 1') TO 's3://" + name + "/out/' IAM_ROLE '" + role
                        + "' CSV PARALLEL OFF ENCRYPTED KMS_KEY_ID '" + key + "'");
        CopyStatementParser.S3CopyFrom copy = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY t FROM 's3://" + name + "/out/' IAM_ROLE '" + role + "' CSV");

        // A client's connection has a thread of its own, which no request is served on.
        String loaded;
        try (ExecutorService connection = Executors.newSingleThreadExecutor()) {
            loaded = connection.submit(() -> {
                try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(unload, s3, iam,
                        new RedshiftRoleCaller(ACCOUNT, List.of(role)), null)) {
                    collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
                    collector.complete();
                }
                S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(copy, s3, iam,
                        new RedshiftRoleCaller(ACCOUNT, List.of(role)));
                ByteArrayOutputStream backend = new ByteArrayOutputStream();
                S3CopySimulator.streamCopyInput(input, backend);
                S3CopySimulator.releaseCopySession(input);
                // One CopyData frame: its type, its length and the object's bytes.
                return backend.toString(StandardCharsets.UTF_8).substring(5);
            }).get();
        }

        assertEquals("1\n", loaded);
        S3Object stored = RequestScopes.callAs(ACCOUNT, REGION, () -> s3.getObjectMetadata(name, "out/000", null));
        assertEquals("aws:kms", stored.getServerSideEncryption());
    }
}
