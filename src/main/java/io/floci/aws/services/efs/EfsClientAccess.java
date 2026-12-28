package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.FileSystem;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Decides, with IAM enforcement on, whether a client may mount a file system through a mount target and whether it may
 * write to it, as "Amazon EFS evaluates the file system's IAM resource policy, which is called a file system policy,
 * along with any identity-based IAM policies". A client that mounts without IAM authorization is anonymous, and the
 * file system policy decides alone. The default policy of a file system without one "does not use IAM to authenticate",
 * so that a role needs no permission there, of whichever account it is, and only what denies it the mount refuses it.
 *
 * <p>A file system of another account is reached only from a VPC it has a mount target in, a shared one, as "file
 * system and mount target DNS names are not resolvable from outside the VPC where they exist". Of the client's own
 * account Floci does not ask for one.
 *
 * <p>{@code elasticfilesystem:ClientRootAccess} is not decided: a local volume cannot give the root user less than
 * another user.
 *
 * @see <a href="https://docs.aws.amazon.com/efs/latest/ug/iam-access-control-nfs-efs.html">AWS's page</a>
 */
@ApplicationScoped
public class EfsClientAccess {

    static final String MOUNT = "elasticfilesystem:ClientMount";
    static final String WRITE = "elasticfilesystem:ClientWrite";
    static final String ROOT_ACCESS = "elasticfilesystem:ClientRootAccess";

    private static final Logger LOG = Logger.getLogger(EfsClientAccess.class);

    /**
     * Who mounts a file system, and how.
     *
     * @param account the account of the client
     * @param region  the Region of the client, and so of the file system
     * @param vpcId   finds the VPC the client is in, null in none; asked only for a file system of another account
     * @param tls     whether the client encrypts in transit
     * @param iam     whether the client mounts with IAM authorization, as {@code roleArn}
     * @param roleArn the role whose credentials the client has, null for none
     */
    public record Client(String account, String region, Supplier<String> vpcId, boolean tls, boolean iam,
                         String roleArn) {
    }

    /**
     * What a client may do.
     *
     * @param accessPoint the access point it mounts through, null for none
     * @param writable    whether it may write, or only read
     */
    public record Mount(AccessPointDescription accessPoint, boolean writable) {
    }

    /** A mount the file system refuses, in the words of the client's {@code mount} command. */
    public static final class MountRefusedException extends Exception {

        public MountRefusedException(String message) {
            super(message);
        }
    }

    private final EfsService efs;
    private final RoleResourceAccessAuthorizer roles;
    private final CallerCallAuthorizer callers;

    @Inject
    public EfsClientAccess(EfsService efs, RoleResourceAccessAuthorizer roles, CallerCallAuthorizer callers) {
        this.efs = efs;
        this.roles = roles;
        this.callers = callers;
    }

    /**
     * Decides the mount of {@code fileSystemId}, through the access point {@code accessPointId} unless that is null.
     *
     * @throws MountRefusedException when the client may not mount it
     */
    public Mount require(Client client, String fileSystemId, String accessPointId) throws MountRefusedException {
        Optional<FileSystem> found = efs.fileSystemReachedFrom(client.account(), client.region(), fileSystemId);
        if (found.isEmpty()) {
            LOG.infov("The file system {0} does not exist in {1}, so it is not mounted", fileSystemId,
                    client.region());
            throw unresolved(client, fileSystemId);
        }
        return require(client, found.get(), accessPointId);
    }

    /**
     * As {@link #require(Client, String, String)}, for a client that names the access point by its ARN, and so the
     * account the file system is of.
     */
    public Mount require(Client client, String accessPointArn) throws MountRefusedException {
        Optional<AccessPointDescription> point = efs.findAccessPointByArn(accessPointArn);
        AwsArnUtils.Arn arn = AwsArnUtils.parse(accessPointArn);
        Optional<FileSystem> found = point.filter(ignored -> arn.region().equals(client.region()))
                .flatMap(existing -> efs.fileSystemReachedFrom(arn.accountId(), arn.region(),
                        existing.getFileSystemId()));
        if (found.isEmpty()) {
            LOG.infov("The access point {0} does not exist in {1}, so it is not mounted", accessPointArn,
                    client.region());
            throw denied();
        }
        return require(client, found.get(), point.get().getAccessPointId());
    }

    private Mount require(Client client, FileSystem fileSystem, String accessPointId) throws MountRefusedException {
        String arn = fileSystem.getFileSystemArn();
        if (!client.account().equals(AwsArnUtils.parse(arn).accountId())
                && !efs.hasMountTargetIn(fileSystem, client.vpcId().get())) {
            LOG.infov("{0} has no mount target in the VPC of the client of account {1}, so it is not mounted", arn,
                    client.account());
            throw unresolved(client, fileSystem.getFileSystemId());
        }
        AccessPointDescription accessPoint = null;
        if (accessPointId != null) {
            accessPoint = efs.accessPointOf(fileSystem, accessPointId).orElse(null);
            if (accessPoint == null) {
                LOG.infov("{0} has no access point {1}, so it is not mounted", arn, accessPointId);
                throw denied();
            }
        }
        Map<String, List<String>> keys = keys(client, accessPoint);
        if (!allows(client, MOUNT, arn, keys)) {
            throw denied();
        }
        return new Mount(accessPoint, allows(client, WRITE, arn, keys));
    }

    /** The keys AWS's page lists for clients, but for {@code aws:SourceIp}, which only a public address has. */
    private static Map<String, List<String>> keys(Client client, AccessPointDescription accessPoint) {
        Map<String, List<String>> keys = new HashMap<>();
        keys.put("aws:SecureTransport", List.of(Boolean.toString(client.tls())));
        keys.put("elasticfilesystem:AccessedViaMountTarget", List.of("true"));
        keys.put("elasticfilesystem:AccessedViaRegionalEndpoint", List.of("false"));
        if (accessPoint != null) {
            keys.put("elasticfilesystem:AccessPointArn", List.of(accessPoint.getAccessPointArn()));
        }
        return keys;
    }

    private boolean allows(Client client, String action, String arn, Map<String, List<String>> keys) {
        String refusal;
        if (!client.iam()) {
            refusal = callers.authorizeAnonymousResource(action, arn, keys) == Decision.ALLOW ? null
                    : "the file system policy does not allow it to a client without IAM authorization";
        } else if (client.roleArn() == null || client.roleArn().isBlank()) {
            refusal = "the client has no role to authorize";
        } else if (!client.account().equals(AwsArnUtils.accountOrDefault(client.roleArn(), null))) {
            refusal = "the role " + client.roleArn() + " is of another account than the client";
        } else if (efs.storedFileSystemPolicy(AwsArnUtils.parse(arn)).isEmpty()) {
            refusal = roles.serviceCallDenial(client.roleArn(), action, arn, client.region(), keys).orElse(null);
        } else {
            refusal = roles.serviceCallRefusal(client.roleArn(), action, arn, client.region(), keys).orElse(null);
        }
        if (refusal != null) {
            LOG.infov("IAM enforcement DENY: {0} on {1}: {2}", action, arn, refusal);
        }
        return refusal == null;
    }

    private static MountRefusedException denied() {
        return new MountRefusedException("mount.nfs4: access denied by server while mounting 127.0.0.1:/");
    }

    private static MountRefusedException unresolved(Client client, String fileSystemId) {
        return new MountRefusedException("mount.nfs4: Failed to resolve server " + fileSystemId + ".efs."
                + client.region() + "." + AwsRegions.dnsSuffixFor(client.region())
                + ": Name or service not known.");
    }
}
