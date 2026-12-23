package io.floci.aws.services.pipes;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.msk.MskScramSecretsService;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.model.ClientAuthentication;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.RoleSecretReader.Failure;
import io.floci.aws.services.secretsmanager.RoleSecretReader.RoleSecret;
import io.floci.aws.services.secretsmanager.RoleSecretReader.SecretReadException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PipesMskAccessTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "111111111111";
    private static final String ROLE = "arn:aws:iam::111111111111:role/pipe-role";
    private static final String CLUSTER = "arn:aws:kafka:eu-west-1:111111111111:cluster/demo/abc-1";
    private static final String SECRET = "arn:aws:secretsmanager:eu-west-1:111111111111:secret:AmazonMSK_alice-AbCdEf";
    private static final String SCRAM_ONLY = "{\"sasl\": {\"scram\": {\"enabled\": true}}}";
    private static final String SCRAM_AND_IAM =
            "{\"sasl\": {\"scram\": {\"enabled\": true}, \"iam\": {\"enabled\": true}}}";
    private static final String IAM_ONLY = "{\"sasl\": {\"iam\": {\"enabled\": true}}}";
    private static final String WITH_SECRET = "{\"Credentials\": {\"SaslScram512Auth\": \"" + SECRET + "\"}}";

    private MskService mskService;
    private MskScramSecretsService scramSecrets;
    private RoleSecretReader secretReader;
    private ServiceRoleAuthorizer authorizer;
    private PipesMskAccess access;

    @BeforeEach
    void setUp() {
        mskService = mock(MskService.class);
        when(mskService.requiresCredentials(any())).thenCallRealMethod();
        when(mskService.takesScram(any())).thenCallRealMethod();
        when(mskService.takesIam(any())).thenCallRealMethod();
        scramSecrets = mock(MskScramSecretsService.class);
        secretReader = mock(RoleSecretReader.class);
        authorizer = mock(ServiceRoleAuthorizer.class);
        access = new PipesMskAccess(mskService, scramSecrets, secretReader, authorizer);
    }

    // Catches: a pipe without credentials that reads a cluster which refuses every other client without them.
    @Test
    void aPipeWithoutASecretIsRefusedByAClusterThatTakesOnlyScramClients() {
        String refusal = refusal(SCRAM_ONLY, "{}");

        assertTrue(refusal.contains("Credentials.SaslScram512Auth"), refusal);
        verifyNoInteractions(authorizer);
    }

    // Catches: an associated secret that is refused, or one read as anyone but the pipe's role.
    @Test
    void anAssociatedSecretThePipesRoleMayReadIsAccepted() throws Exception {
        when(secretReader.read(ROLE, ACCOUNT, "pipes.amazonaws.com", SECRET, "eu-west-1"))
                .thenReturn(new RoleSecret(SECRET, MAPPER.readTree("{}")));
        when(scramSecrets.hasUserOf(CLUSTER, SECRET)).thenReturn(true);

        assertDoesNotThrow(() -> require(SCRAM_ONLY, WITH_SECRET));
        assertDoesNotThrow(() -> require(SCRAM_AND_IAM, WITH_SECRET));

        verifyNoInteractions(authorizer);
    }

    // Catches: a secret taken for a sign-in because it is there, whoever's it is.
    @ParameterizedTest
    @ValueSource(strings = {SCRAM_ONLY, SCRAM_AND_IAM})
    void aSecretTheClusterHasNoUserOfIsRefused(String authentication) throws Exception {
        when(secretReader.read(ROLE, ACCOUNT, "pipes.amazonaws.com", SECRET, "eu-west-1"))
                .thenReturn(new RoleSecret(SECRET, MAPPER.readTree("{}")));

        String refusal = refusal(authentication, WITH_SECRET);

        assertTrue(refusal.contains(SECRET + " is not associated with the cluster"), refusal);
    }

    // Catches: a secret associated with a cluster that has SASL/SCRAM off standing in for what the pipe's role may do.
    @Test
    void aSecretOpensNoClusterThatHasScramOff() throws Exception {
        when(secretReader.read(ROLE, ACCOUNT, "pipes.amazonaws.com", SECRET, "eu-west-1"))
                .thenReturn(new RoleSecret(SECRET, MAPPER.readTree("{}")));
        when(scramSecrets.hasUserOf(CLUSTER, SECRET)).thenReturn(true);

        String refusal = refusal(IAM_ONLY, WITH_SECRET);

        assertTrue(refusal.contains("The cluster has SASL/SCRAM authentication off"), refusal);
        verifyNoInteractions(secretReader, authorizer);
    }

    // Catches: an associated secret that stands in for the permission to read it.
    @Test
    void aSecretThePipesRoleMayNotReadIsRefused() {
        when(secretReader.read(ROLE, ACCOUNT, "pipes.amazonaws.com", SECRET, "eu-west-1"))
                .thenThrow(new SecretReadException(Failure.ACCESS_DENIED, "the role may not read it"));
        when(scramSecrets.hasUserOf(CLUSTER, SECRET)).thenReturn(true);

        String refusal = refusal(SCRAM_ONLY, WITH_SECRET);

        assertTrue(refusal.contains("the role may not read it"), refusal);
    }

    // Catches: a certificate Floci does not check that opens the cluster.
    @ParameterizedTest
    @ValueSource(strings = {SCRAM_ONLY, SCRAM_AND_IAM, IAM_ONLY})
    void aClientCertificateIsRefusedAsNothingChecksIt(String authentication) {
        String refusal = refusal(authentication,
                "{\"Credentials\": {\"ClientCertificateTlsAuth\": \"" + SECRET + "\"}}");

        assertTrue(refusal.contains("Floci cannot check a client certificate"), refusal);
        verifyNoInteractions(authorizer);
    }

    // Catches: a pipe without a secret whose role is not asked for what IAM authentication asks of it.
    @ParameterizedTest
    @ValueSource(strings = {SCRAM_AND_IAM, IAM_ONLY})
    void withoutASecretTheRoleSignsInWhereTheClusterHasIamOn(String authentication) {
        when(authorizer.refusal(anyString(), anyString(), anyString(), any(), anyList())).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> require(authentication, "{}"));

        String topic = "arn:aws:kafka:eu-west-1:111111111111:topic/demo/abc-1/orders";
        String group = "arn:aws:kafka:eu-west-1:111111111111:group/demo/abc-1/readers";
        verify(authorizer).refusal(ROLE, ACCOUNT, "pipes.amazonaws.com",
                "arn:aws:pipes:eu-west-1:111111111111:pipe/orders-pipe", List.of(
                        new Permission("kafka-cluster:Connect", CLUSTER),
                        new Permission("kafka-cluster:DescribeTopic", topic),
                        new Permission("kafka-cluster:ReadData", topic),
                        new Permission("kafka-cluster:AlterGroup", group),
                        new Permission("kafka-cluster:DescribeGroup", group),
                        new Permission("kafka-cluster:DescribeClusterDynamicConfiguration", CLUSTER)));

        when(authorizer.refusal(anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(Optional.of("the role may not connect"));
        String refusal = refusal(authentication, "{}");
        assertTrue(refusal.contains("the role may not connect"), refusal);
    }

    // Catches: a check that takes a pipe away from a cluster every client reads without credentials.
    @ParameterizedTest
    @ValueSource(strings = {"{}",
            "{\"sasl\": {\"scram\": {\"enabled\": true}}, \"unauthenticated\": {\"enabled\": true}}",
            "{\"sasl\": {\"iam\": {\"enabled\": true}}, \"unauthenticated\": {\"enabled\": true}}"})
    void aClusterThatTakesClientsWithoutCredentialsAsksAPipeForNone(String authentication) {
        assertDoesNotThrow(() -> require(authentication, "{}"));

        verifyNoInteractions(secretReader, scramSecrets, authorizer);
    }

    private String refusal(String authentication, String parameters) {
        AwsException error = assertThrows(AwsException.class, () -> require(authentication, parameters));
        assertEquals("ValidationException", error.getErrorCode());
        assertTrue(error.getMessage().startsWith("Pipe orders-pipe cannot sign in to MSK cluster " + CLUSTER + ". "),
                error.getMessage());
        return error.getMessage();
    }

    private void require(String authentication, String parameters) {
        Pipe pipe = new Pipe();
        pipe.setName("orders-pipe");
        pipe.setArn("arn:aws:pipes:eu-west-1:111111111111:pipe/orders-pipe");
        pipe.setAccountId(ACCOUNT);
        pipe.setRoleArn(ROLE);
        MskCluster cluster = new MskCluster(CLUSTER, "demo", "3.6.0");
        cluster.setClientAuthentication(MAPPER.readValue(authentication, ClientAuthentication.class));
        access.require(pipe, cluster, MAPPER.readTree(parameters), "orders", "readers");
    }
}
