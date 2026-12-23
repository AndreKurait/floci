package io.floci.aws.services.msk;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.AwsTestClients;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.empty;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One-broker MSK clusters, each in a VPC of its own, and what a container on a Docker network reaches of them, for the
 * checks of MSK's backend network. The probes run on the images the clusters run on: a connection is socat's, and the
 * Kafka client is the broker's rpk. That one has no IAM sign-in, so a client with one is librdkafka's, which the image
 * of Floci's Kafka REST bridge has.
 */
final class MskNetworkChecks {

    static final Region REGION = Region.US_EAST_1;

    // What it sends is compressed, which librdkafka leaves out where it does not see a broker's support for it.
    private static final String IAM_CLIENT = """
            import pathlib, sys, time
            from confluent_kafka import Consumer, KafkaException, Producer
            from confluent_kafka.admin import AdminClient, NewTopic

            servers, token, authority, topic, value = sys.argv[1:]
            pathlib.Path('/tmp/ca.pem').write_text(authority)
            client = {'bootstrap.servers': servers, 'security.protocol': 'SASL_SSL', 'sasl.mechanisms': 'OAUTHBEARER',
                      'ssl.ca.location': '/tmp/ca.pem', 'oauth_cb': lambda _: (token, time.time() + 900)}

            def delivered(error, message):
                if error:
                    raise KafkaException(error)
                print('delivered', flush=True)

            admin = AdminClient(client)
            admin.poll(1)
            admin.create_topics([NewTopic(topic, 1, 1)], request_timeout=20)[topic].result(30)
            print('created ' + topic, flush=True)
            producer = Producer({**client, 'compression.type': 'gzip'})
            producer.produce(topic, value.encode(), on_delivery=delivered)
            if producer.flush(20):
                sys.exit('nothing was delivered')
            consumer = Consumer({**client, 'group.id': 'readers', 'auto.offset.reset': 'earliest'})
            consumer.subscribe([topic])
            record = consumer.poll(30)
            if record is None or record.error():
                sys.exit('nothing was read: ' + str(record and record.error()))
            consumer.commit(record, asynchronous=False)
            print('read ' + record.value().decode(), flush=True)
            consumer.close()
            """;

    private final DockerClient docker;
    private final URI endpoint;
    private final List<Runnable> cleanup = new ArrayList<>();

    /**
     * An ACTIVE cluster of one broker.
     *
     * @param brokerName    the broker's DNS name
     * @param brokerAddress its address in the cluster's subnet; null when it is served in none
     */
    record Cluster(String account, String name, String arn, String brokerName, String brokerAddress) {
    }

    /** A SCRAM user, as a Kafka client signs in. */
    record Credentials(String username, String password) {
    }

    /** How a client's container ended, and what it printed. */
    private record Finished(int exit, String log) {
    }

    /** A listener on a container's own address, by what it is. */
    record Target(String what, String address, int port) {
    }

    /** The checks against the Floci that answers at {@code endpoint}, whose containers {@code docker} runs. */
    MskNetworkChecks(DockerClient docker, URI endpoint) {
        this.docker = docker;
        this.endpoint = endpoint;
    }

    /** Deletes the clusters and VPCs made, newest first: a cluster's addresses hold its subnet until it is gone. */
    void deleteClusters() {
        List<Executable> steps = cleanup.reversed().stream().<Executable>map(step -> step::run).toList();
        assertAll("the clusters and their VPCs", steps);
    }

    /** Creates a cluster of {@code account} in a new VPC of {@code prefix}{@code .0.0/16}, and waits for it. */
    Cluster cluster(String account, String prefix) {
        return cluster(account, prefix, "");
    }

    /** As {@link #cluster(String, String)}, for one whose clients sign in with SCRAM and in no other way. */
    Cluster scramCluster(String account, String prefix) {
        return cluster(account, prefix, ", \"clientAuthentication\": {\"sasl\": {\"scram\": {\"enabled\": true}}}");
    }

    /** As {@link #cluster(String, String)}, for one whose clients sign in with IAM and in no other way. */
    Cluster iamCluster(String account, String prefix) {
        return cluster(account, prefix, ", \"clientAuthentication\": {\"sasl\": {\"iam\": {\"enabled\": true}}}");
    }

    private Cluster cluster(String account, String prefix, String moreMembers) {
        String subnetId;
        try (Ec2Client ec2 = ec2(account)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
            cleanup.add(() -> {
                try (Ec2Client client = ec2(account)) {
                    client.deleteVpc(r -> r.vpcId(vpcId));
                }
            });
            String created = ec2.createSubnet(r -> r.vpcId(vpcId).cidrBlock(prefix + ".1.0/24")).subnet().subnetId();
            cleanup.add(() -> {
                try (Ec2Client client = ec2(account)) {
                    client.deleteSubnet(r -> r.subnetId(created));
                }
            });
            subnetId = created;
        }
        return clusterIn(account, subnetId, moreMembers);
    }

    /** Creates a cluster of {@code account} in a subnet EC2 does not have, so served in no VPC, and waits for it. */
    Cluster clusterOutsideVpcs(String account) {
        return clusterIn(account, "subnet-0123456789abcdef0", "");
    }

    private Cluster clusterIn(String account, String subnetId, String moreMembers) {
        String name = "it-msk-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = msk(account).contentType("application/json")
                .body("{\"clusterName\": \"" + name + "\", \"kafkaVersion\": \"3.6.0\", "
                        + "\"numberOfBrokerNodes\": 1, \"brokerNodeGroupInfo\": {"
                        + "\"instanceType\": \"kafka.m5.large\", \"clientSubnets\": [\"" + subnetId + "\"]}"
                        + moreMembers + "}")
                .when().post("/v1/clusters")
                .then().statusCode(200)
                .extract().path("clusterArn");
        cleanup.add(() -> msk(account).delete("/v1/clusters/{clusterArn}", arn).then().statusCode(200));
        awaitActive(account, arn);
        JsonPath nodes = msk(account).get("/v1/clusters/{clusterArn}/nodes", arn)
                .then().statusCode(200).extract().jsonPath();
        return new Cluster(account, name, arn,
                nodes.getString("nodeInfoList[0].brokerNodeInfo.endpoints[0]"),
                nodes.getString("nodeInfoList[0].brokerNodeInfo.clientVpcIpAddress"));
    }

    /** Waits for the cluster to be served by another broker container than {@code previous}, and to be ACTIVE. */
    void awaitRestarted(Cluster cluster, InspectContainerResponse previous) {
        await("another broker of " + cluster.name()).atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                .until(() -> containersOf(cluster, null).map(Container::getId)
                        .anyMatch(id -> !id.equals(previous.getId())));
        awaitActive(cluster.account(), cluster.arn());
    }

    /** Waits for the cluster to be ACTIVE, which it is once its broker answers. */
    private void awaitActive(String account, String clusterArn) {
        await("MSK cluster " + clusterArn + " ACTIVE").atMost(Duration.ofMinutes(2))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> "ACTIVE".equals(msk(account).get("/v1/clusters/{clusterArn}", clusterArn)
                        .then().extract().path("clusterInfo.state")));
    }

    /**
     * Associates a new secret holding {@code credentials} with the cluster, whose broker has the user then.
     *
     * @return the secret's ARN
     */
    String addScramUser(Cluster cluster, Credentials credentials) {
        String secretArn;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), cluster.account(), REGION, endpoint);
             SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), cluster.account(),
                     REGION, endpoint)) {
            String keyId = kms.createKey().keyMetadata().keyId();
            secretArn = secrets.createSecret(r -> r.name("AmazonMSK_" + cluster.name()).kmsKeyId(keyId)
                    .secretString("{\"username\": \"" + credentials.username() + "\", \"password\": \""
                            + credentials.password() + "\"}")).arn();
        }
        msk(cluster.account()).contentType("application/json").body(Map.of("secretArnList", List.of(secretArn)))
                .when().post("/v1/clusters/{clusterArn}/scram-secrets", cluster.arn())
                .then().statusCode(200).body("unprocessedScramSecrets", empty());
        return secretArn;
    }

    String bootstrapBrokers(Cluster cluster) {
        return bootstrapBrokers(cluster, "bootstrapBrokerString");
    }

    /** What a client of a cluster that takes only SCRAM ones is given. */
    String scramBootstrapBrokers(Cluster cluster) {
        return bootstrapBrokers(cluster, "bootstrapBrokerStringSaslScram");
    }

    /** What a client of a cluster that takes IAM ones is given. */
    String iamBootstrapBrokers(Cluster cluster) {
        return bootstrapBrokers(cluster, "bootstrapBrokerStringSaslIam");
    }

    private String bootstrapBrokers(Cluster cluster, String member) {
        return msk(cluster.account()).get("/v1/clusters/{clusterArn}/bootstrap-brokers", cluster.arn())
                .then().statusCode(200).extract().path(member);
    }

    /** The cluster's broker. */
    InspectContainerResponse broker(Cluster cluster) {
        return ofCluster(cluster, null);
    }

    /** The relay that publishes the broker's host listener, as one does with Floci in a container. */
    InspectContainerResponse hostRelay(Cluster cluster) {
        return ofCluster(cluster, RedpandaManager.HOST_RELAY_COMPONENT);
    }

    /** Whether a relay publishes the host listener of the cluster's broker. */
    boolean hasHostRelay(Cluster cluster) {
        return containersOf(cluster, RedpandaManager.HOST_RELAY_COMPONENT).findAny().isPresent();
    }

    private InspectContainerResponse ofCluster(Cluster cluster, String component) {
        return only("the container " + component + " of " + cluster.name(), containersOf(cluster, component));
    }

    private Stream<Container> containersOf(Cluster cluster, String component) {
        return docker.listContainersCmd()
                .withLabelFilter(ContainerStorageHelper.resourceIdentityLabels("msk", cluster.name(),
                        cluster.account(), REGION.id()))
                .exec().stream()
                .filter(container -> Objects.equals(component,
                        container.getLabels().get(ContainerStorageHelper.COMPONENT_LABEL)));
    }

    /** The only container labelled {@code component}, whichever cluster it is for. */
    InspectContainerResponse component(String component) {
        return only("the container " + component, docker.listContainersCmd()
                .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, component)).exec().stream());
    }

    /** The Docker network of the cluster's VPC, which the relay holding its broker's address there is on. */
    String vpcNetwork(Cluster cluster, String backend) {
        List<String> networks = networks(brokerRelay(cluster)).stream()
                .filter(network -> !network.equals(backend)).toList();
        assertEquals(1, networks.size(), "a broker's relay is on MSK's backend network and its VPC's: " + networks);
        return networks.getFirst();
    }

    private InspectContainerResponse brokerRelay(Cluster cluster) {
        return only("the relay of " + cluster.brokerAddress(), docker.listContainersCmd()
                .withLabelFilter(Map.of(ContainerStorageHelper.SERVICE_LABEL, MskBrokerAddresses.SERVICE,
                        ContainerStorageHelper.ACCOUNT_LABEL, cluster.account()))
                .exec().stream());
    }

    private InspectContainerResponse only(String what, Stream<Container> containers) {
        List<String> ids = containers.map(Container::getId).toList();
        assertEquals(1, ids.size(), what);
        return docker.inspectContainerCmd(ids.getFirst()).exec();
    }

    static List<String> networks(InspectContainerResponse container) {
        return container.getNetworkSettings().getNetworks().keySet().stream().sorted().toList();
    }

    static String address(InspectContainerResponse container, String network) {
        return container.getNetworkSettings().getNetworks().get(network).getIpAddress();
    }

    /** The listeners every {@code broker} has on {@code network}: two for Kafka clients and its admin API. */
    static List<Target> listeners(InspectContainerResponse broker, String network) {
        String address = address(broker, network);
        return List.of(internalListener(broker, network),
                new Target("the broker's VPC listener", address, RedpandaManager.KAFKA_VPC_LISTENER_PORT),
                adminApi(broker, network));
    }

    static Target internalListener(InspectContainerResponse broker, String network) {
        return new Target("the broker's internal listener", address(broker, network), RedpandaManager.KAFKA_PORT);
    }

    static Target adminApi(InspectContainerResponse broker, String network) {
        return new Target("the broker's admin API", address(broker, network), RedpandaManager.ADMIN_PORT);
    }

    /** The broker's listeners that ask for no credentials whatever its cluster asks of Kafka clients. */
    static List<Target> uncheckedListeners(InspectContainerResponse broker, String network) {
        String address = address(broker, network);
        return List.of(adminApi(broker, network), new Target("the brokers' own RPC", address, 33145),
                new Target("the broker's HTTP proxy", address, 8082),
                new Target("the broker's schema registry", address, 8081));
    }

    /** The listener for clients on the Docker host, of a broker that has one. */
    static Target hostListener(InspectContainerResponse broker, String network) {
        return new Target("the broker's host listener", address(broker, network),
                RedpandaManager.KAFKA_HOST_LISTENER_PORT);
    }

    /**
     * Asserts that a container on {@code network}, also joined to {@code alsoOn} straight through Docker when it is
     * set, connects to every one of {@code targets}, or to none.
     */
    void assertConnects(boolean expected, String network, String alsoOn, List<Target> targets) {
        String image = brokerRelayImage();
        assertAll("from " + network + (alsoOn == null ? "" : " and " + alsoOn), targets.stream()
                .<Executable>map(target -> () -> assertEquals(expected, connects(image, network, alsoOn, target),
                        target.toString()))
                .toList());
    }

    private String brokerRelayImage() {
        return docker.listContainersCmd()
                .withLabelFilter(Map.of(ContainerStorageHelper.SERVICE_LABEL, MskBrokerAddresses.SERVICE))
                .exec().getFirst().getImage();
    }

    // Bounded, since a connection Docker's isolation drops would otherwise wait out TCP's timeout.
    private boolean connects(String image, String network, String alsoOn, Target target) throws InterruptedException {
        CreateContainerResponse probe = docker.createContainerCmd(image)
                .withEntrypoint("socat")
                .withCmd("-u", "OPEN:/dev/null",
                        "TCP:" + target.address() + ":" + target.port() + ",connect-timeout=5")
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network))
                .exec();
        try {
            if (alsoOn != null) {
                docker.connectToNetworkCmd().withNetworkId(alsoOn).withContainerId(probe.getId()).exec();
            }
            docker.startContainerCmd(probe.getId()).exec();
            return 0 == docker.waitContainerCmd(probe.getId()).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
        } finally {
            docker.removeContainerCmd(probe.getId()).withForce(true).exec();
        }
    }

    /**
     * Asserts that a Kafka client on {@code network}, bootstrapping from {@code bootstrap}, creates {@code topic},
     * produces {@code value} to it and reads it back. The client follows the address the broker answers it with, so
     * that address is one it reaches too.
     *
     * @param hosts names it resolves beside Docker's, as {@code name:address}
     */
    void assertProducesAndConsumes(String network, List<String> hosts, String bootstrap, String topic, String value)
            throws InterruptedException {
        assertProducesAndConsumes(network, hosts, bootstrap, null, topic, value);
    }

    /** As the other, for a client that signs in with {@code credentials}, or with none when they are null. */
    void assertProducesAndConsumes(String network, List<String> hosts, String bootstrap, Credentials credentials,
                                   String topic, String value) throws InterruptedException {
        String options = options(bootstrap, credentials);
        Finished client = kafkaClient(network, hosts, "rpk topic create " + topic + " -p 1" + options
                + " && echo " + value + " | rpk topic produce " + topic + options
                + " && rpk topic consume " + topic + " -n 1 -f 'read %v\\n'" + options);
        assertEquals(0, client.exit(), client.log());
        assertEquals(1, client.log().lines().filter(("read " + value)::equals).count(), client.log());
    }

    /**
     * Asserts that a Kafka client that signs in with {@code credentials}, or with none when they are null, is told
     * nothing of the cluster: listing its topics fails and names no {@code topic}, one the cluster has.
     */
    void assertRefused(String network, List<String> hosts, String bootstrap, Credentials credentials, String topic)
            throws InterruptedException {
        Finished client = kafkaClient(network, hosts, "rpk topic list" + options(bootstrap, credentials));
        assertNotEquals(0, client.exit(), client.log());
        assertFalse(client.log().contains(topic), client.log());
    }

    /**
     * Asserts that a client on {@code network} that signs in with IAM, by {@code token}, creates {@code topic},
     * produces {@code value} to it and reads it back as a member of a group.
     *
     * @param image one with Python and librdkafka's client for it
     */
    void assertIamClientProducesAndConsumes(String image, String network, List<String> hosts, String bootstrap,
                                            String token, String topic, String value) throws InterruptedException {
        Finished client = iamClient(image, network, hosts, bootstrap, token, topic, value);
        assertEquals(0, client.exit(), client.log());
        assertEquals(1, client.log().lines().filter(("read " + value)::equals).count(), client.log());
    }

    /** Asserts that the same client is told that its {@code token} gives no access, and gets no further. */
    void assertIamClientRefused(String image, String network, List<String> hosts, String bootstrap, String token,
                                String topic) throws InterruptedException {
        Finished client = iamClient(image, network, hosts, bootstrap, token, topic, "unsigned");
        assertNotEquals(0, client.exit(), client.log());
        assertTrue(client.log().contains("Access denied"), client.log());
        assertFalse(client.log().contains("created "), client.log());
    }

    private Finished iamClient(String image, String network, List<String> hosts, String bootstrap, String token,
                               String topic, String value) throws InterruptedException {
        String certificateAuthority = given().port(endpoint.getPort()).get("/_floci/ca.pem")
                .then().statusCode(200).extract().asString();
        return run(image, network, hosts, List.of("python", "-c", IAM_CLIENT), List.of(bootstrap, token,
                certificateAuthority, topic, value));
    }

    /**
     * Asserts that a pipe from {@code topic} of the cluster to a queue delivers the record holding {@code value}.
     *
     * @param scramSecret the secret the pipe signs in with; null for none
     */
    void assertDeliveredByAPipe(Cluster cluster, String scramSecret, String topic, String value) {
        String pipe = "/v1/pipes/" + cluster.name();
        String credentials = scramSecret == null ? ""
                : ", \"Credentials\": {\"SaslScram512Auth\": \"" + scramSecret + "\"}";
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), cluster.account(), REGION, endpoint)) {
            String queueUrl = sqs.createQueue(r -> r.queueName(cluster.name())).queueUrl();
            String queueArn = sqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            signed(cluster.account(), "pipes").contentType("application/json")
                    .body("""
                            {"Source": "%s", "Target": "%s", "RoleArn": "arn:aws:iam::%s:role/pipe-role",
                             "DesiredState": "RUNNING", "SourceParameters": {"ManagedStreamingKafkaParameters":
                             {"TopicName": "%s", "StartingPosition": "TRIM_HORIZON"%s}}}
                            """.formatted(cluster.arn(), queueArn, cluster.account(), topic, credentials))
                    .when().post(pipe)
                    .then().statusCode(200);
            // Kafka's records reach a pipe's target with their values in base64.
            String encoded = Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
            await("the pipe's delivery").atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2))
                    .until(() -> sqs.receiveMessage(r -> r.queueUrl(queueUrl)).messages().stream()
                            .anyMatch(message -> message.body().contains(encoded)));
        } finally {
            signed(cluster.account(), "pipes").when().delete(pipe);
        }
    }

    private static String options(String bootstrap, Credentials credentials) {
        return " -X brokers=" + bootstrap + (credentials == null ? "" : " -X sasl.mechanism=SCRAM-SHA-512 -X user="
                + credentials.username() + " -X pass=" + credentials.password());
    }

    private Finished kafkaClient(String network, List<String> hosts, String command) throws InterruptedException {
        String image = docker.listContainersCmd()
                .withLabelFilter(Map.of(ContainerStorageHelper.SERVICE_LABEL, RedpandaManager.SERVICE)).exec().stream()
                .filter(container -> container.getLabels().get(ContainerStorageHelper.COMPONENT_LABEL) == null)
                .findFirst().orElseThrow().getImage();
        return run(image, network, hosts, List.of("sh", "-c"), List.of(command));
    }

    private Finished run(String image, String network, List<String> hosts, List<String> entrypoint,
                         List<String> command) throws InterruptedException {
        CreateContainerResponse client = docker.createContainerCmd(image)
                .withEntrypoint(entrypoint)
                .withCmd(command)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network)
                        .withExtraHosts(hosts.toArray(String[]::new)))
                .exec();
        try {
            docker.startContainerCmd(client.getId()).exec();
            int exit = docker.waitContainerCmd(client.getId()).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(90, TimeUnit.SECONDS);
            return new Finished(exit, log(client.getId()));
        } finally {
            docker.removeContainerCmd(client.getId()).withForce(true).exec();
        }
    }

    private String log(String container) throws InterruptedException {
        StringBuilder out = new StringBuilder();
        docker.logContainerCmd(container).withStdOut(true).withStdErr(true)
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        out.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                })
                .awaitCompletion(30, TimeUnit.SECONDS);
        return out.toString();
    }

    private Ec2Client ec2(String account) {
        return AwsTestClients.create(Ec2Client.builder(), account, REGION, endpoint);
    }

    private RequestSpecification msk(String account) {
        return signed(account, "kafka");
    }

    private RequestSpecification signed(String account, String service) {
        return given().port(endpoint.getPort()).header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                + "/20261222/" + REGION.id() + "/" + service + "/aws4_request, SignedHeaders=host, Signature=abc");
    }
}
