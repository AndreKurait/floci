package io.floci.aws.services.msk;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ImageProvider;
import io.floci.aws.services.msk.MskNetworkChecks.Cluster;
import io.floci.aws.services.msk.MskNetworkChecks.Target;
import io.floci.aws.services.msk.iam.MskIamListeners;
import io.floci.aws.services.msk.iam.MskIamTestSigner;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksVpcNetworksProfile;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A cluster whose clients sign in with IAM and in no other way. At its broker's address in the VPC a Kafka client with
 * a signature of a user's access key creates a topic, produces, and reads as a member of a group, and one that signed
 * with another secret is refused. The port for clients without credentials does not answer there.
 */
@QuarkusTest
@TestProfile(EksVpcNetworksProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class MskIamDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Inject
    DockerClient docker;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    ImageProvider images;

    @Inject
    EmulatorConfig config;

    @TestHTTPResource("/")
    URI endpoint;

    private MskNetworkChecks checks;

    @BeforeEach
    void requireDocker() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available");
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        checks = new MskNetworkChecks(docker, endpoint);
    }

    @AfterEach
    void deleteClusters() {
        if (checks != null) {
            checks.deleteClusters();
        }
    }

    @Test
    void onlyAClientWithASignatureUsesAnIamCluster() throws Exception {
        String image = images.ensureImageExists(config.services().pipes().kafkaRestBridge().defaultImage());
        Cluster cluster = checks.iamCluster(ACCOUNT, "10.194");
        String bootstrap = cluster.brokerName() + ":" + MskIamListeners.PORT;
        assertEquals(bootstrap, checks.iamBootstrapBrokers(cluster));
        String vpc = checks.vpcNetwork(cluster, backendNetworks.networkName(RedpandaManager.SERVICE));
        List<String> brokerInVpc = List.of(cluster.brokerName() + ":" + cluster.brokerAddress());

        String user = "it-msk-" + UUID.randomUUID().toString().substring(0, 8);
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, MskNetworkChecks.REGION, endpoint)) {
            iam.createUser(r -> r.userName(user));
            AccessKey key = iam.createAccessKey(r -> r.userName(user)).accessKey();
            try {
                checks.assertIamClientProducesAndConsumes(image, vpc, brokerInVpc, bootstrap,
                        token(key.accessKeyId(), key.secretAccessKey()), "orders", "paid");
                checks.assertIamClientRefused(image, vpc, brokerInVpc, bootstrap,
                        token(key.accessKeyId(), "not-" + key.secretAccessKey()), "refunds");
            } finally {
                iam.deleteAccessKey(r -> r.userName(user).accessKeyId(key.accessKeyId()));
                iam.deleteUser(r -> r.userName(user));
            }
        }

        checks.assertConnects(true, vpc, null, List.of(new Target("the broker for IAM clients",
                cluster.brokerAddress(), MskIamListeners.PORT)));
        checks.assertConnects(false, vpc, null, List.of(new Target("the broker for clients without credentials",
                cluster.brokerAddress(), RedpandaManager.KAFKA_PORT)));
    }

    private static String token(String accessKeyId, String secretKey) {
        return new MskIamTestSigner().credentials(accessKeyId, secretKey, null).token();
    }
}
