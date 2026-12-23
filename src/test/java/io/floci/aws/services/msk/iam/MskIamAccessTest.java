package io.floci.aws.services.msk.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MskIamAccessTest {

    private static final String ACCOUNT = "000000000000";
    private static final AwsArnUtils.Arn CLUSTER = AwsArnUtils.parse("arn:aws:kafka:us-east-1:" + ACCOUNT
            + ":cluster/orders/11111111-2222-3333-4444-555555555555-1");
    private static final String BROKER = "b-1.orders.abc123.c1.kafka.us-east-1.amazonaws.com";
    private static final Set<String> BROKERS = Set.of(BROKER, BROKER.replace("b-1", "b-2"));
    private static final String KEY = "AKIAEXAMPLEKAFKA0001";

    private final IamService iamService = mock(IamService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final MskIamAccess access = new MskIamAccess(iamService, enforcement, new ObjectMapper());

    @BeforeEach
    void theClustersAccountHasAKey() {
        when(iamService.findSecretKeyInAnyAccount(KEY, null))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey("stored-secret", ACCOUNT)));
        when(iamService.resolveAccountId(KEY)).thenReturn(Optional.of(ACCOUNT));
    }

    // Catches: a client that signs as AWS's libraries do turned away, by either of MSK's two mechanisms.
    @Test
    void aClientSignsInWithEitherMechanismAtAnyBrokerOfTheCluster() {
        MskIamTestSigner signer = signer();

        assertTrue(signIn("AWS_MSK_IAM", signer.awsMskIam(BROKER)).isPresent());
        assertTrue(signIn("AWS_MSK_IAM", signer.awsMskIam(BROKER.replace("b-1", "B-2"))).isPresent());
        assertTrue(signIn("OAUTHBEARER", signer.oauthBearer()).isPresent());
        assertTrue(signIn("AWS_MSK_IAM", new MskIamTestSigner().awsMskIam(BROKER)).isPresent(), "the local test key");
    }

    // Catches: a session's credentials taken without its token, or refused with it.
    @Test
    void aSessionSignsInWithItsToken() {
        String session = "ASIAEXAMPLEKAFKA0001";
        when(iamService.findSecretKeyInAnyAccount(session, "a/session+token=="))
                .thenReturn(Optional.of(new IamService.OwnedSecretKey("session-secret", null)));
        when(iamService.resolveAccountId(session)).thenReturn(Optional.of(ACCOUNT));

        MskIamTestSigner signer = new MskIamTestSigner().credentials(session, "session-secret", "a/session+token==");
        assertTrue(signIn("AWS_MSK_IAM", signer.awsMskIam(BROKER)).isPresent());
        assertTrue(signIn("OAUTHBEARER", signer.oauthBearer()).isPresent());
        assertRefused("without its token", new MskIamTestSigner().credentials(session, "session-secret", null));
    }

    // Catches: a signature made for anything but this cluster and this moment let in.
    @Test
    void aSignatureThatIsNotForThisClusterNowIsRefused() {
        Map<String, MskIamTestSigner> signers = new LinkedHashMap<>();
        signers.put("with another secret", signer().credentials(KEY, "guessed", null));
        signers.put("with a key nobody has", signer().credentials("AKIAEXAMPLEKAFKA0002", "stored-secret", null));
        signers.put("for another service", signer().service("sts"));
        signers.put("for another action", signer().action("kafka-cluster:DescribeCluster"));
        signers.put("too long ago", signer().signedAt(Instant.now().minus(Duration.ofMinutes(16))));
        signers.put("for a later time", signer().signedAt(Instant.now().plus(Duration.ofHours(1))));
        signers.put("for longer than MSK takes", signer().expiry(Duration.ofHours(12)));

        signers.forEach(this::assertRefused);
        assertFalse(signIn("AWS_MSK_IAM", signer().region("eu-west-1").awsMskIam(BROKER)).isPresent());
        assertFalse(signIn("OAUTHBEARER", signer().region("eu-west-1").oauthBearer()).isPresent());
        assertFalse(signIn("AWS_MSK_IAM", signer().awsMskIam("b-1.stock.def456.c1.kafka.us-east-1.amazonaws.com"))
                .isPresent(), "for another cluster's broker");
        assertFalse(signIn("OAUTHBEARER", MskIamTestSigner.bearer(signer().token("sts.us-east-1.amazonaws.com")))
                .isPresent(), "for another host");
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    // Catches: a message that is not one of its mechanism's failing the connection some other way than as a refusal.
    @Test
    void aMessageThatIsNoSignInIsRefused() {
        for (String message : List.of("", "{}", "[]", "null", "{\"version\":\"2020_10_22\"}", "{", "n,,\u0001\u0001",
                "\u0000alice\u0000secret")) {
            assertFalse(signIn("AWS_MSK_IAM", bytes(message)).isPresent(), message);
            assertFalse(signIn("OAUTHBEARER", bytes(message)).isPresent(), message);
        }
        String json = StandardCharsets.UTF_8.decode(signer().awsMskIam(BROKER)).toString();
        assertFalse(signIn("AWS_MSK_IAM", bytes(json.replace("2020_10_22", "2030_01_01"))).isPresent());
        for (String token : List.of("%%%", "", "aHR0cHM6Ly8", "bm90IGEgdXJs")) {
            assertFalse(signIn("OAUTHBEARER", MskIamTestSigner.bearer(token)).isPresent(), token);
        }
        assertFalse(signIn("PLAIN", signer().awsMskIam(BROKER)).isPresent(), "another mechanism");
    }

    // Catches: a key of another account let in to a cluster by its own account's policies.
    @Test
    void aKeyOfAnotherAccountIsRefused() {
        when(iamService.resolveAccountId(KEY)).thenReturn(Optional.of("111111111111"));

        assertRefused("another account's", signer());
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    // Catches: a caller let in whose policies do not let it connect, or one let in when that cannot be decided.
    @Test
    void aCallerThatMayNotConnectIsRefused() {
        when(enforcement.signedCallerRefusal(anyString(), eq("kafka-cluster:Connect"), eq(CLUSTER.toString()),
                anyMap())).thenReturn(refusal()).thenThrow(new IllegalStateException("policies unreadable"));

        assertFalse(signIn("AWS_MSK_IAM", signer().awsMskIam(BROKER)).isPresent());
        assertFalse(signIn("AWS_MSK_IAM", signer().awsMskIam(BROKER)).isPresent());
    }

    // Catches: an action checked on another resource than AWS has it on, or as another caller than the one that
    // signed in.
    @Test
    void eachActionIsCheckedOnItsResourceAsTheCallerThatSignedIn() {
        KafkaRequestGate.Permissions permissions = signIn("OAUTHBEARER", signer().oauthBearer()).orElseThrow();
        String path = "orders/11111111-2222-3333-4444-555555555555-1/";

        assertTrue(permissions.allows(KafkaPermission.READ_DATA, "paid"));
        assertTrue(permissions.allows(KafkaPermission.ALTER_GROUP, "billing"));
        assertTrue(permissions.allows(KafkaPermission.ALTER_TRANSACTIONAL_ID, "tx"));
        assertTrue(permissions.allows(KafkaPermission.WRITE_DATA_IDEMPOTENTLY));

        ArgumentCaptor<String> authorization = ArgumentCaptor.captor();
        String arn = "arn:aws:kafka:us-east-1:" + ACCOUNT + ":";
        verify(enforcement).signedCallerRefusal(authorization.capture(), eq("kafka-cluster:ReadData"),
                eq(arn + "topic/" + path + "paid"), eq(Map.of("aws:SecureTransport", List.of("true"))));
        verify(enforcement).signedCallerRefusal(anyString(), eq("kafka-cluster:AlterGroup"),
                eq(arn + "group/" + path + "billing"), anyMap());
        verify(enforcement).signedCallerRefusal(anyString(), eq("kafka-cluster:AlterTransactionalId"),
                eq(arn + "transactional-id/" + path + "tx"), anyMap());
        verify(enforcement).signedCallerRefusal(anyString(), eq("kafka-cluster:WriteDataIdempotently"),
                eq(CLUSTER.toString()), anyMap());
        assertTrue(authorization.getValue().contains("Credential=" + KEY + "/"), authorization.getValue());
        assertTrue(authorization.getValue().contains("/us-east-1/kafka-cluster/aws4_request"),
                authorization.getValue());
    }

    // Catches: an open connection that keeps what a policy, or a deleted key, took from its caller.
    @Test
    void aKeyThatGoesAndAPolicyThatChangesCountOnAnOpenConnection() {
        KafkaRequestGate.Permissions permissions = signIn("AWS_MSK_IAM", signer().awsMskIam(BROKER)).orElseThrow();
        assertTrue(permissions.allows(KafkaPermission.READ_DATA, "paid"));

        when(enforcement.signedCallerRefusal(anyString(), eq("kafka-cluster:ReadData"), anyString(), anyMap()))
                .thenReturn(refusal());
        assertFalse(permissions.allows(KafkaPermission.READ_DATA, "paid"));
        assertTrue(permissions.allows(KafkaPermission.WRITE_DATA, "paid"));

        when(iamService.resolveAccountId(KEY)).thenReturn(Optional.empty());
        assertFalse(permissions.allows(KafkaPermission.WRITE_DATA, "paid"));
        when(iamService.resolveAccountId(KEY)).thenThrow(new IllegalStateException("keys unreadable"));
        assertFalse(permissions.allows(KafkaPermission.WRITE_DATA, "paid"));
    }

    // Catches: China's and GovCloud's clients turned away: the signers sign for the commercial host there too.
    @Test
    void aTokenOfAnotherPartitionIsSignedForTheHostItsSignersUse() {
        AwsArnUtils.Arn china = AwsArnUtils.parse("arn:aws-cn:kafka:cn-north-1:" + ACCOUNT + ":cluster/orders/abc-1");
        MskIamTestSigner signer = signer().region("cn-north-1");

        for (String host : List.of("kafka.cn-north-1.amazonaws.com", "kafka.cn-north-1.amazonaws.com.cn")) {
            assertTrue(access.signIn("OAUTHBEARER", MskIamTestSigner.bearer(signer.token(host)), china, BROKERS)
                    .isPresent(), host);
        }
        assertEquals("arn:aws-cn:kafka:cn-north-1:" + ACCOUNT + ":topic/orders/abc-1/paid",
                KafkaPermission.READ_DATA.resource(china, "paid"));
    }

    private void assertRefused(String what, MskIamTestSigner signer) {
        assertFalse(signIn("AWS_MSK_IAM", signer.awsMskIam(BROKER)).isPresent(), what);
        assertFalse(signIn("OAUTHBEARER", signer.oauthBearer()).isPresent(), what);
    }

    private Optional<KafkaRequestGate.Permissions> signIn(String mechanism, ByteBuffer message) {
        return access.signIn(mechanism, message, CLUSTER, BROKERS);
    }

    private static MskIamTestSigner signer() {
        return new MskIamTestSigner().credentials(KEY, "stored-secret", null);
    }

    private static Optional<IamEnforcementFilter.CallerRefusal> refusal() {
        return Optional.of(new IamEnforcementFilter.CallerRefusal("arn:aws:iam::" + ACCOUNT + ":user/u", null,
                "User: u is not authorized"));
    }

    private static ByteBuffer bytes(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    }
}
