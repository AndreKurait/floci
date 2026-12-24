package io.floci.aws.services.msk.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MSK's IAM access control against Floci's own policy evaluation, IAM enforcement on. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class MskIamAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String PATH = "orders/11111111-2222-3333-4444-555555555555-1";
    private static final AwsArnUtils.Arn CLUSTER = AwsArnUtils.parse("arn:aws:kafka:" + REGION + ":" + ACCOUNT
            + ":cluster/" + PATH);
    private static final String BROKER = "b-1.orders.abc123.c1.kafka.us-east-1.amazonaws.com";

    @Inject
    IamService iamService;

    @Inject
    MskIamAccess access;

    @Inject
    MskService msk;

    @Inject
    ObjectMapper mapper;

    // Catches: a policy written as the MSK developer guide has it not taking effect on its topics and groups, or
    // reaching past them.
    @Test
    void aPolicyOfTheDeveloperGuidesFormAllowsWhatItNames() {
        String prefix = "arn:aws:kafka:" + REGION + ":" + ACCOUNT + ":";
        String policy = policy(
                allow(List.of("kafka-cluster:Connect"), prefix + "cluster/" + PATH),
                allow(List.of("kafka-cluster:*Topic*", "kafka-cluster:ReadData"), prefix + "topic/orders/*/paid-*"),
                allow(List.of("kafka-cluster:AlterGroup"), prefix + "group/" + PATH + "/billing"));

        asUserWith(policy, signer -> {
            KafkaRequestGate.Permissions permissions = signIn(signer).orElseThrow();
            assertTrue(permissions.allows(KafkaPermission.READ_DATA, "paid-2026"));
            assertTrue(permissions.allows(KafkaPermission.DESCRIBE_TOPIC, "paid-2026"));
            assertTrue(permissions.allows(KafkaPermission.ALTER_GROUP, "billing"));
            assertFalse(permissions.allows(KafkaPermission.WRITE_DATA, "paid-2026"), "another action");
            assertFalse(permissions.allows(KafkaPermission.READ_DATA, "refunds"), "another topic");
            assertFalse(permissions.allows(KafkaPermission.ALTER_GROUP, "audit"), "another group");
            assertFalse(permissions.allows(KafkaPermission.DESCRIBE_CLUSTER), "another action on the cluster");
        });
    }

    // Catches: a user without kafka-cluster:Connect on this cluster signed in to it.
    @Test
    void withoutConnectOnTheClusterNobodySignsIn() {
        asUserWith(policy(allow(List.of("kafka:*"), "*")),
                signer -> assertFalse(signIn(signer).isPresent(), "MSK's own actions are not its brokers'"));
        asUserWith(policy(allow(List.of("kafka-cluster:Connect"), CLUSTER.toString().replace("orders", "stock"))),
                signer -> assertFalse(signIn(signer).isPresent(), "another cluster's"));
    }

    // Catches: the cluster's policy deciding its IAM clients' connections alone: a topic or group it denies read by a
    // client whose own policy allows it, or one it grants the client refused.
    @Test
    void theClustersPolicyDecidesItsTopicsAndGroupsToo() {
        String name = "policy-" + UUID.randomUUID().toString().substring(0, 8);
        AwsArnUtils.Arn cluster = AwsArnUtils.parse(RequestScopes.callAs(ACCOUNT, REGION,
                () -> msk.createCluster(name).getClusterArn()));
        String topics = cluster.toString().replace(":cluster/", ":topic/") + "/";
        String groups = cluster.toString().replace(":cluster/", ":group/") + "/";
        String transactions = cluster.toString().replace(":cluster/", ":transactional-id/") + "/";
        try {
            asUserWith(policy(allow(List.of("kafka-cluster:Connect"), cluster.toString()),
                    allow(List.of("kafka-cluster:ReadData"), topics + "*"),
                    allow(List.of("kafka-cluster:AlterGroup"), groups + "*"),
                    allow(List.of("kafka-cluster:AlterTransactionalId"), transactions + "*")), signer -> {
                KafkaRequestGate.Permissions permissions = access.signIn("AWS_MSK_IAM", signer.awsMskIam(BROKER),
                        cluster, Set.of(BROKER)).orElseThrow();
                assertTrue(permissions.allows(KafkaPermission.READ_DATA, "refunds"), "no cluster policy yet");
                assertFalse(permissions.allows(KafkaPermission.WRITE_DATA, "paid"), "granted by nothing yet");

                String user = iamService.resolveCallerArn(signer.accessKeyId()).orElseThrow();
                RequestScopes.runAs(ACCOUNT, REGION, () -> msk.putClusterPolicy(cluster.toString(), null, policy(
                        named(user, "Deny", "kafka-cluster:ReadData", topics + "refunds"),
                        named(user, "Deny", "kafka-cluster:AlterGroup", groups + "audit"),
                        named(user, "Deny", "kafka-cluster:AlterTransactionalId", transactions + "audit"),
                        named(user, "Allow", "kafka-cluster:DescribeTransactionalId", transactions + "billing"),
                        named(user, "Allow", "kafka-cluster:WriteData", topics + "paid"))));

                assertFalse(permissions.allows(KafkaPermission.READ_DATA, "refunds"), "denied by the cluster's policy");
                assertTrue(permissions.allows(KafkaPermission.READ_DATA, "paid"), "another topic");
                assertFalse(permissions.allows(KafkaPermission.ALTER_GROUP, "audit"), "denied by the cluster's policy");
                assertTrue(permissions.allows(KafkaPermission.ALTER_GROUP, "billing"), "another group");
                assertTrue(permissions.allows(KafkaPermission.WRITE_DATA, "paid"), "granted by the cluster's policy");
                assertFalse(permissions.allows(KafkaPermission.WRITE_DATA, "refunds"), "granted on another topic");
                assertFalse(permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID, "audit"),
                        "denied by the cluster's policy");
                assertTrue(permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID, "billing"), "another ID");
                assertTrue(permissions.allows(KafkaPermission.DESCRIBE_TRANSACTIONAL_ID, "billing"),
                        "granted by the cluster's policy");
                assertFalse(permissions.allows(KafkaPermission.DESCRIBE_TRANSACTIONAL_ID, "refunds"),
                        "granted on another ID");
            });
        } finally {
            RequestScopes.runAs(ACCOUNT, REGION, () -> msk.deleteCluster(cluster.toString()));
        }
    }

    private static Map<String, Object> named(String user, String effect, String action, String resource) {
        return Map.of("Effect", effect, "Principal", Map.of("AWS", user), "Action", action, "Resource", resource);
    }

    private Optional<KafkaRequestGate.Permissions> signIn(MskIamTestSigner signer) {
        Optional<KafkaRequestGate.Permissions> bearer = access.signIn("OAUTHBEARER", signer.oauthBearer(), CLUSTER,
                Set.of(BROKER));
        Optional<KafkaRequestGate.Permissions> json = access.signIn("AWS_MSK_IAM", signer.awsMskIam(BROKER), CLUSTER,
                Set.of(BROKER));
        assertTrue(bearer.isPresent() == json.isPresent(), "both mechanisms decide alike");
        return json;
    }

    private void asUserWith(String policy, Consumer<MskIamTestSigner> check) {
        String user = "kafka-" + UUID.randomUUID().toString().substring(0, 8);
        AccessKey key = RequestScopes.callAs(ACCOUNT, REGION, () -> {
            iamService.createUser(user, "/");
            iamService.putUserPolicy(user, "data", policy);
            return iamService.createAccessKey(user);
        });
        try {
            check.accept(new MskIamTestSigner().credentials(key.getAccessKeyId(), key.getSecretAccessKey(), null));
        } finally {
            RequestScopes.runAs(ACCOUNT, REGION, () -> {
                iamService.deleteAccessKey(user, key.getAccessKeyId());
                iamService.deleteUserPolicy(user, "data");
                iamService.deleteUser(user);
            });
        }
    }

    private static Map<String, Object> allow(List<String> actions, String resource) {
        return Map.of("Effect", "Allow", "Action", actions, "Resource", resource);
    }

    @SafeVarargs
    private String policy(Map<String, Object>... statements) {
        return mapper.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(statements)));
    }
}
