package io.floci.aws.services.pipes;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.msk.KafkaReadPermissions;
import io.floci.aws.services.msk.MskScramSecretsService;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.RoleSecretReader.RoleSecret;
import io.floci.aws.services.secretsmanager.RoleSecretReader.SecretReadException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Decides whether a pipe may read an MSK cluster that takes no clients without credentials. The Kafka REST bridge
 * reads such a cluster on a listener that asks for none, so what the broker would check is checked here, before the
 * bridge is asked for anything: the pipe's SASL/SCRAM secret or, without one, its role where the cluster has IAM
 * authentication on. AWS picks between the two the same way.
 */
@ApplicationScoped
public class PipesMskAccess {

    private static final String PIPES_PRINCIPAL = ServicePrincipals.of("pipes");

    private final MskService mskService;
    private final MskScramSecretsService scramSecrets;
    private final RoleSecretReader secretReader;
    private final ServiceRoleAuthorizer authorizer;

    @Inject
    public PipesMskAccess(MskService mskService, MskScramSecretsService scramSecrets, RoleSecretReader secretReader,
                          ServiceRoleAuthorizer authorizer) {
        this.mskService = mskService;
        this.scramSecrets = scramSecrets;
        this.secretReader = secretReader;
        this.authorizer = authorizer;
    }

    /**
     * Refuses a pipe that could not sign in to {@code cluster}, its source.
     *
     * @param parameters the pipe's {@code ManagedStreamingKafkaParameters}
     * @throws AwsException when the cluster takes only clients with credentials and the pipe has none it accepts
     */
    void require(Pipe pipe, MskCluster cluster, JsonNode parameters, String topic, String groupId) {
        if (!mskService.requiresCredentials(cluster)) {
            return;
        }
        JsonNode credentials = parameters.path("Credentials");
        String scramSecret = PipesTargetInvoker.text(credentials, "SaslScram512Auth");
        if (scramSecret != null && !mskService.takesScram(cluster)) {
            // A secret can be associated with such a cluster too, and signs nobody in to it.
            throw refused(pipe, cluster, "The cluster has SASL/SCRAM authentication off, so name no "
                    + "SaslScram512Auth secret: the pipe signs in as its role.");
        } else if (scramSecret != null) {
            requireAssociatedSecret(pipe, cluster, scramSecret);
        } else if (credentials.hasNonNull("ClientCertificateTlsAuth")) {
            throw refused(pipe, cluster, "Floci cannot check a client certificate, so name a SaslScram512Auth secret "
                    + "or, for a cluster with IAM authentication on, no credentials.");
        } else if (mskService.takesIam(cluster)) {
            requireRole(pipe, cluster, topic, groupId);
        } else {
            throw refused(pipe, cluster, "The cluster takes only SASL/SCRAM clients, so the pipe needs an associated "
                    + "secret in SourceParameters.ManagedStreamingKafkaParameters.Credentials.SaslScram512Auth.");
        }
    }

    /**
     * An associated secret is what the broker's user is made of, so a pipe that may read one has that user's
     * credentials.
     */
    private void requireAssociatedSecret(Pipe pipe, MskCluster cluster, String secretId) {
        AwsArnUtils.Arn clusterArn = AwsArnUtils.parse(cluster.getClusterArn());
        RoleSecret secret;
        try {
            secret = secretReader.read(pipe.getRoleArn(), accountOf(pipe), PIPES_PRINCIPAL, secretId,
                    clusterArn.region());
        } catch (SecretReadException e) {
            throw refused(pipe, cluster, e.getMessage());
        }
        if (!scramSecrets.hasUserOf(cluster.getClusterArn(), secret.arn())) {
            throw refused(pipe, cluster, "Secret " + secret.arn() + " is not associated with the cluster, or its user "
                    + "is not on the broker.");
        }
    }

    private void requireRole(Pipe pipe, MskCluster cluster, String topic, String groupId) {
        AwsArnUtils.Arn clusterArn = AwsArnUtils.parse(cluster.getClusterArn());
        List<Permission> permissions = new ArrayList<>(KafkaReadPermissions.of(clusterArn, topic, groupId));
        permissions.add(new Permission("kafka-cluster:DescribeClusterDynamicConfiguration", clusterArn.toString()));
        Optional<String> refusal = authorizer.refusal(pipe.getRoleArn(), accountOf(pipe), PIPES_PRINCIPAL,
                pipe.getArn(), permissions);
        if (refusal.isPresent()) {
            throw refused(pipe, cluster, refusal.get());
        }
    }

    private static String accountOf(Pipe pipe) {
        return pipe.getAccountId() != null ? pipe.getAccountId() : AwsArnUtils.parse(pipe.getArn()).accountId();
    }

    private static AwsException refused(Pipe pipe, MskCluster cluster, String reason) {
        return new AwsException("ValidationException", "Pipe " + pipe.getName() + " cannot sign in to MSK cluster "
                + cluster.getClusterArn() + ". " + reason, 400);
    }
}
