package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.spectrum.SpectrumColumn;
import io.floci.aws.services.redshift.spectrum.SpectrumExternalSchema;
import io.floci.aws.services.redshift.spectrum.SpectrumExternalTable;
import io.floci.aws.services.redshift.spectrum.SpectrumReadException;
import io.floci.aws.services.redshift.spectrum.SpectrumRow;
import io.floci.aws.services.redshift.spectrum.SpectrumS3Reader;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement S3 asks AWS KMS for the key of an encrypted object as whoever COPY, UNLOAD and Redshift
 * Spectrum reach S3 as: the statement's role or the owner of its access key. The statements run on a thread of their
 * own, as a client's connection does, which no request is served on.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftS3KeyIamIntegrationTest {

    private static final String ACCOUNT = "571092846310";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String DENIED = "42501";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI baseUri;

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    private String bucket;
    private String key;

    @BeforeEach
    void createEncryptedBucket() {
        bucket = uniqueName("redshift-key-");
        EnforcementFixtures.createBucket(cleanup, baseUri.getPort(), auth(ACCOUNT, "s3"), bucket);
        key = createKey();
        encryptWith(key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " MANIFEST"})
    void aCopyReadsAnEncryptedObjectOnlyAsARoleThatMayDecryptWithItsKey(String manifest) throws Exception {
        put("in/data.csv", "1,a\n");
        put("manifest.json", "{\"entries\":[{\"url\":\"s3://" + bucket + "/in/data.csv\",\"mandatory\":true}]}");
        String role = createRole(reads());
        String copy = "COPY t FROM 's3://" + bucket + (manifest.isEmpty() ? "/in/" : "/manifest.json")
                + "' IAM_ROLE '" + role + "' CSV" + manifest;

        assertDenied(() -> copy(copy, role));

        allow(role, reads() + "," + statement("Allow", "kms:Decrypt", key));
        assertEquals("1,a\n", copy(copy, role));
    }

    // Catches: the JSONPaths file is read as Floci itself, whatever its key lets the role do.
    @Test
    void aCopyReadsItsJsonPathsFileOnlyAsARoleThatMayDecryptWithItsKey() throws Exception {
        put("paths/columns.json", "{\"jsonpaths\":[\"$.id\"]}");
        String dataKey = createKey();
        encryptWith(dataKey);
        put("in/data.json", "{\"id\":1}");
        String reads = reads() + "," + statement("Allow", "kms:Decrypt", dataKey);
        String role = createRole(reads);
        String copy = "COPY t (id) FROM 's3://" + bucket + "/in/' IAM_ROLE '" + role + "' JSON 's3://" + bucket
                + "/paths/columns.json'";

        assertDenied(() -> copy(copy, role));

        allow(role, reads + "," + statement("Allow", "kms:Decrypt", key));
        assertEquals("1\n", copy(copy, role));
    }

    @Test
    void aCopyWithAccessKeysReadsAnEncryptedObjectOnlyAsAUserWhoMayDecryptWithItsKey() throws Exception {
        put("in/data.csv", "1,a\n");
        String user = uniqueName("redshift-key-");
        String authorization = auth(ACCOUNT, "iam");
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), authorization, user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, user, "p", policyOf(reads()));
        String copy = "COPY t FROM 's3://" + bucket + "/in/' ACCESS_KEY_ID '" + keys.accessKeyId()
                + "' SECRET_ACCESS_KEY '" + keys.secretAccessKey() + "' CSV";

        assertDenied(() -> copy(copy, null));

        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, user, "p",
                policyOf(reads() + "," + statement("Allow", "kms:Decrypt", key)));
        assertEquals("1,a\n", copy(copy, null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUnloadWritesEncryptedObjectsOnlyAsARoleThatMayUseTheirKey(boolean named) throws Exception {
        String used = named ? createKey() : key;
        String writes = statement("Allow", "s3:PutObject", "arn:aws:s3:::" + bucket + "/*") + ","
                + statement("Allow", "s3:ListBucket", "arn:aws:s3:::" + bucket);
        String role = createRole(writes);
        String unload = "UNLOAD ('SELECT 1') TO 's3://" + bucket + "/out/' IAM_ROLE '" + role
                + "' CSV MANIFEST PARALLEL OFF" + (named ? " ENCRYPTED KMS_KEY_ID '" + used + "'" : "");

        assertDenied(() -> unload(unload, role));
        assertEquals(List.of(), keysUnder("out/"));

        allow(role, writes + "," + statement("Allow", "kms:GenerateDataKey", used));
        unload(unload, role);
        assertEquals(List.of("out/000", "out/manifest"), keysUnder("out/"));
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3")).get("/" + bucket + "/out/000")
                .then().statusCode(200);
        assertEquals(used, given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"))
                .get("/" + bucket + "/out/manifest").header("x-amz-server-side-encryption-aws-kms-key-id"));
    }

    @Test
    void spectrumReadsAnEncryptedObjectOnlyAsARoleThatMayDecryptWithItsKey() throws Exception {
        put("events/data.csv", "1\n");
        String role = createRole(reads());

        SpectrumReadException refused = assertThrows(SpectrumReadException.class, () -> spectrumRows(role));
        assertEquals(DENIED, refused.sqlState());

        allow(role, reads() + "," + statement("Allow", "kms:Decrypt", key));
        assertEquals(List.of(new SpectrumRow(List.of("1"))), spectrumRows(role));
    }

    private void assertDenied(Executable statement) {
        S3CopySimulator.S3TransferException refused =
                assertThrows(S3CopySimulator.S3TransferException.class, statement);
        assertEquals(DENIED, refused.sqlState(), refused.getMessage());
        assertTrue(refused.getCause().getMessage().contains("kms:"), refused.getCause().getMessage());
    }

    private String copy(String sql, String role) throws Exception {
        CopyStatementParser.S3CopyFrom statement = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(sql);
        return onConnectionThread(() -> {
            S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(statement, s3, iam,
                    new RedshiftRoleCaller(ACCOUNT, roles(role)));
            try {
                ByteArrayOutputStream backend = new ByteArrayOutputStream();
                S3CopySimulator.streamCopyInput(input, backend);
                // One CopyData frame: its type, its length and the object's bytes.
                return backend.toString(StandardCharsets.UTF_8).substring(5);
            } finally {
                S3CopySimulator.releaseCopySession(input);
            }
        });
    }

    private void unload(String sql, String role) throws Exception {
        CopyStatementParser.S3Unload statement = (CopyStatementParser.S3Unload) CopyStatementParser.parse(sql);
        onConnectionThread(() -> {
            try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(statement, s3, iam,
                    new RedshiftRoleCaller(ACCOUNT, roles(role)), null)) {
                collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
                collector.complete();
            }
            return null;
        });
    }

    private List<SpectrumRow> spectrumRows(String role) throws Exception {
        SpectrumSession session = new SpectrumSession(ACCOUNT, "cluster-1", "dev", List.of(role), false);
        SpectrumExternalSchema schema = new SpectrumExternalSchema(ACCOUNT, "dev", "analytics",
                "s3://" + bucket + "/events/", role);
        SpectrumExternalTable table = new SpectrumExternalTable(ACCOUNT, "dev", "analytics", "events",
                List.of(new SpectrumColumn("value", SpectrumColumn.Type.VARCHAR)), "s3://" + bucket + "/events/", ',',
                '"', '\\', "\\N", 0);
        return onConnectionThread(() -> {
            try (Stream<SpectrumRow> rows = new SpectrumS3Reader(s3, iam).read(session, schema, table)) {
                return rows.toList();
            }
        });
    }

    private static List<String> roles(String role) {
        return role == null ? List.of() : List.of(role);
    }

    private static <T> T onConnectionThread(Callable<T> statement) throws Exception {
        try (ExecutorService connection = Executors.newSingleThreadExecutor()) {
            return connection.submit(statement).get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    private String reads() {
        return statement("Allow", "s3:GetObject", "arn:aws:s3:::" + bucket + "/*") + ","
                + statement("Allow", "s3:ListBucket", "arn:aws:s3:::" + bucket);
    }

    private String createKey() {
        return EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT, "kms"),
                "alias/" + uniqueName("redshift-key-"));
    }

    private String createRole(String statements) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", uniqueName("redshift-key-"),
                TRUST, policyOf(statements));
    }

    private void allow(String role, String statements) {
        query(baseUri.getPort(), auth(ACCOUNT, "iam"), "PutRolePolicy",
                "RoleName", role.substring(role.lastIndexOf('/') + 1), "PolicyName", "p",
                "PolicyDocument", policyOf(statements)).statusCode(200);
    }

    private void encryptWith(String kmsKey) {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3")).queryParam("encryption", "")
                .body("<ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>"
                        + "<SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>" + kmsKey + "</KMSMasterKeyID>"
                        + "</ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>")
                .put("/" + bucket).then().statusCode(200);
    }

    private void put(String name, String body) {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3")).body(body)
                .put("/" + bucket + "/" + name).then().statusCode(200);
    }

    private List<String> keysUnder(String prefix) {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"))
                .queryParam("list-type", "2").queryParam("prefix", prefix).get("/" + bucket)
                .then().statusCode(200).extract().xmlPath().getList("ListBucketResult.Contents.Key", String.class);
    }
}
