package io.floci.aws.services.emr;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ZipFixtures;
import io.floci.core.docker.ContainerExec;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EmrRequests.emr;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The PEM certificates EMR's tests give a cluster's in-transit encryption, made as the guide makes them for a cluster
 * in us-east-1: a self-signed certificate for its nodes' private DNS names, which they trust too.
 */
final class EmrCertificateFixtures {

    static final CertificateGenerator.GeneratedCertificate CERTIFICATE = new CertificateGenerator()
            .generateSelfSignedCertificate("*.ec2.internal", List.of(), KeyAlgorithm.RSA_2048);
    /** Where {@link #trustingCertificate} writes CERTIFICATE in a node's container. */
    static final String CERTIFICATE_FILE = "/tmp/floci-ca.pem";

    private EmrCertificateFixtures() {
    }

    /**
     * The files of a zip file of CERTIFICATE, by name: its private key, its chain and its trusted certificates, in a
     * map the caller may change.
     */
    static Map<String, String> certificateFiles() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(EmrTlsCertificates.PRIVATE_KEY, CERTIFICATE.privateKeyPem());
        files.put(EmrTlsCertificates.CERTIFICATE_CHAIN, CERTIFICATE.certificatePem());
        files.put(EmrTlsCertificates.TRUSTED_CERTIFICATES, CERTIFICATE.certificatePem());
        return files;
    }

    /** The zip file of CERTIFICATE's three files. */
    static byte[] certificatesZip() {
        return ZipFixtures.zipOf(certificateFiles());
    }

    /**
     * A security configuration of in-transit encryption with CERTIFICATE's PEM files, in a zip file in {@code bucket},
     * through {@code s3}, by its name, which starts with {@code prefix}; deleted with {@code cleanup}.
     */
    static String inTransitSecurityConfiguration(S3Client s3, String bucket, String prefix, PartitionCleanup cleanup) {
        String name = prefix + System.nanoTime();
        s3.putObject(request -> request.bucket(bucket).key("certificates/certs.zip"),
                RequestBody.fromBytes(certificatesZip()));
        emr("CreateSecurityConfiguration", JacksonConfig.jsonMapper().createObjectNode().put("Name", name)
                .put("SecurityConfiguration", """
                    {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": false,
                      "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                        "CertificateProviderType": "PEM", "S3Object": "s3://%s/certificates/certs.zip"}}}}"""
                        .formatted(bucket)).toString()).then().statusCode(200);
        cleanup.register(() -> emr("DeleteSecurityConfiguration", "{\"Name\":\"" + name + "\"}"));
        return name;
    }

    /**
     * Runs {@code command} with bash in {@code container}, CERTIFICATE written to {@link #CERTIFICATE_FILE} first, its
     * output merged, two minutes given.
     */
    static ContainerExec.Result trustingCertificate(DockerClient docker, String container, String command) {
        return ContainerExec.runMerged(docker, container, new String[]{"bash", "-c",
                "printf '%s' \"$1\" > " + CERTIFICATE_FILE + " && " + command, "_", CERTIFICATE.certificatePem()}, 120);
    }

    /**
     * Asserts that a cluster's Hive metastore serves TLS on its port with CERTIFICATE, valid for the primary node's
     * name, as {@code container}, one of the cluster's nodes, finds it.
     */
    static void assertMetastoreServesTls(DockerClient docker, String container) {
        ContainerExec.Result metastore = trustingCertificate(docker, container, "openssl s_client -connect"
                + " \"$FLOCI_HDFS_HOST:9083\" -CAfile " + CERTIFICATE_FILE + " -verify_return_error"
                + " -verify_hostname \"$FLOCI_HDFS_HOST\" < /dev/null");
        assertEquals(0, metastore.exitCode(), metastore.summary());
        assertTrue(metastore.stdout().contains("Verify return code: 0 (ok)"), metastore.stdout());
    }
}
