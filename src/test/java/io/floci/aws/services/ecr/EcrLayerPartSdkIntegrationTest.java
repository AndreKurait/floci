package io.floci.aws.services.ecr;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.BatchCheckLayerAvailabilityResponse;
import software.amazon.awssdk.services.ecr.model.InvalidLayerPartException;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The parts of a layer as the AWS SDK sends them. ECR's model gives a part 0 to 20971520 bytes; AWS JSON carries them
 * as base64 text, and it is the bytes that are checked and that reach the registry.
 */
@QuarkusTest
class EcrLayerPartSdkIntegrationTest {

    private static final String REPOSITORY = "layer-part-it/app";
    private static final int MOST = 20 * 1024 * 1024;

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final EcrClient ecr = account.client(EcrClient.builder(), Region.EU_WEST_3);

    @InjectMock
    EcrRegistryManager manager;

    private EcrLifecyclePreviewRegistry registry;

    @BeforeEach
    void createRepository() throws Exception {
        registry = new EcrLifecyclePreviewRegistry();
        registry.runFor(manager);
        ecr.createRepository(r -> r.repositoryName(REPOSITORY));
    }

    @AfterEach
    void deleteRepository() {
        ecr.deleteRepository(r -> r.repositoryName(REPOSITORY).force(true));
        registry.close();
    }

    /** One byte, a few, more than 64 KB, the part size ECR asks for and the most it takes. */
    @ParameterizedTest
    @ValueSource(ints = {1, 1000, 70_000, 10 * 1024 * 1024, MOST})
    void aPartReachesTheRegistryAsItsBytes(int size) {
        byte[] layer = bytes(size);
        String digest = EcrLifecyclePreviewRegistry.digest(layer);
        String upload = open();
        assertEquals(size - 1L, send(upload, 0, layer));
        assertEquals(digest, ecr.completeLayerUpload(r -> r.repositoryName(REPOSITORY).uploadId(upload)
                .layerDigests(digest)).layerDigest());
        BatchCheckLayerAvailabilityResponse stored = ecr.batchCheckLayerAvailability(
                r -> r.repositoryName(REPOSITORY).layerDigests(digest));
        assertEquals((long) size, stored.layers().getFirst().layerSize());
    }

    @Test
    void aLayerIsPutTogetherFromItsParts() {
        int first = 5 * 1024 * 1024;
        byte[] layer = bytes(first + 70_000);
        String digest = EcrLifecyclePreviewRegistry.digest(layer);
        String upload = open();
        assertEquals(first - 1L, send(upload, 0, Arrays.copyOf(layer, first)));
        assertEquals(layer.length - 1L, send(upload, first, Arrays.copyOfRange(layer, first, layer.length)));
        assertEquals(digest, ecr.completeLayerUpload(r -> r.repositoryName(REPOSITORY).uploadId(upload)
                .layerDigests(digest)).layerDigest());
    }

    /** The model allows a part of no bytes, so the upload answers it: no range of bytes names none. */
    @Test
    void anEmptyPartIsAPartThatHoldsNoneOfItsRange() {
        String upload = open();
        assertThrows(InvalidLayerPartException.class, () -> ecr.uploadLayerPart(r -> r.repositoryName(REPOSITORY)
                .uploadId(upload).partFirstByte(0L).partLastByte(0L).layerPartBlob(SdkBytes.fromByteArray(new byte[0]))));
        assertEquals(0L, send(upload, 0, bytes(1)));
    }

    @Test
    void aPartOverTheMostTheModelGivesIsRefused() {
        String upload = open();
        InvalidParameterException refused = assertThrows(InvalidParameterException.class,
                () -> send(upload, 0, bytes(MOST + 1)));
        assertEquals("Invalid parameter at 'layerPartBlob' failed to satisfy constraint: "
                + "'Member must have length less than or equal to " + MOST + "'", refused.awsErrorDetails().errorMessage());
    }

    private String open() {
        return ecr.initiateLayerUpload(r -> r.repositoryName(REPOSITORY)).uploadId();
    }

    private long send(String upload, long first, byte[] part) {
        return ecr.uploadLayerPart(r -> r.repositoryName(REPOSITORY).uploadId(upload).partFirstByte(first)
                .partLastByte(first + part.length - 1).layerPartBlob(SdkBytes.fromByteArray(part))).lastByteReceived();
    }

    private static byte[] bytes(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }
}
