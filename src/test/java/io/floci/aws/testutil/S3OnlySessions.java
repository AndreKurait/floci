package io.floci.aws.testutil;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceCallKey;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.core.storage.StorageBackend;

import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * An IAM holding the credentials the central secret lookup tells apart: an ordinary user key and role session, which
 * every verifier takes, and the sessions Floci mints for its own backends' S3 calls, which only S3's own signature
 * checks verify (an internal presigned URL's, S3 Select's pre-authorized read, a role session restricted to S3, and a
 * forward access session a service completes a caller's request in S3 with); and a service-call key, which only SNS's
 * signature check verifies, for Amazon Managed Service for Prometheus publishing a workspace's alerts.
 */
public final class S3OnlySessions {

    public static final String ACCOUNT = "000000000000";
    public static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/worker";
    public static final String WORKSPACE_ARN = "arn:aws:aps:us-east-1:" + ACCOUNT + ":workspace/ws-fixture";

    /** A credential as a client signs with it. */
    public record Credential(String name, String accessKeyId, String secretAccessKey, String sessionToken) {
        @Override
        public String toString() {
            return name;
        }
    }

    /** The IAM and its credentials. */
    public record Fixture(IamService iam, Credential userKey, Credential roleSession, Credential presigned,
                          Credential preAuthorized, Credential s3Backend, Credential forwarded,
                          Credential serviceCall) {

        /** The sessions only S3's own signature checks may verify. */
        public List<Credential> s3Only() {
            return List.of(presigned, preAuthorized, s3Backend, forwarded);
        }

        /** Every credential only one service's own signature checks may verify: no identity to any other verifier. */
        public List<Credential> restricted() {
            return List.of(presigned, preAuthorized, s3Backend, forwarded, serviceCall);
        }

        /** The credentials every verifier takes. */
        public List<Credential> ordinary() {
            return List.of(userKey, roleSession);
        }
    }

    private S3OnlySessions() {
    }

    public static Fixture create() {
        IamService iam = newIamService();
        iam.createUser("worker-user", "/");
        AccessKey key = iam.createAccessKey("worker-user");
        Instant expiration = Instant.now().plusSeconds(3600);
        Credential userKey = new Credential("user key", key.getAccessKeyId(), key.getSecretAccessKey(), null);
        Credential roleSession = session("role session", "ASIAROLESESSION00001");
        iam.registerSessionForAccount(ACCOUNT, roleSession.accessKeyId(), roleSession.secretAccessKey(),
                roleSession.sessionToken(), ROLE_ARN, expiration, null);
        Credential presigned = session("presigned-URL session", "ASIAPRESIGNED0000001");
        iam.registerPresignedUrlSession(ACCOUNT, presigned.accessKeyId(), presigned.secretAccessKey(),
                presigned.sessionToken(), expiration, null, "s3:GetObject", "arn:aws:s3:::bucket/key");
        Credential preAuthorized = session("pre-authorized session", "ASIAPREAUTHORIZED001");
        iam.registerPreAuthorizedSession(ACCOUNT, preAuthorized.accessKeyId(), preAuthorized.secretAccessKey(),
                preAuthorized.sessionToken(), expiration, null, "s3:GetObject", "arn:aws:s3:::bucket/key");
        Credential s3Backend = session("S3 backend role session", "ASIABACKENDSESSION01");
        iam.registerSessionForAccount(ACCOUNT, s3Backend.accessKeyId(), s3Backend.secretAccessKey(),
                s3Backend.sessionToken(), ROLE_ARN, expiration, null);
        iam.restrictToS3Verification(s3Backend.accessKeyId());
        IamService.ForwardAccessCredentials minted = iam.registerForwardAccessSession(ACCOUNT, userKey.accessKeyId(),
                "athena.amazonaws.com", List.of("bucket/"), List.of("bucket/results/"),
                Duration.ofMinutes(30));
        Credential forwarded = new Credential("forward access session", minted.accessKeyId(),
                minted.secretAccessKey(), minted.sessionToken());
        ServiceCallKey publishKey = iam.registerServiceCallKey("aps", "sns", Set.of("sns:Publish"),
                WORKSPACE_ARN, ACCOUNT);
        Credential serviceCall = new Credential("service-call key", publishKey.accessKeyId(),
                publishKey.secretAccessKey(), null);
        return new Fixture(iam, userKey, roleSession, presigned, preAuthorized, s3Backend, forwarded, serviceCall);
    }

    private static IamService newIamService() {
        try {
            Constructor<IamService> constructor = IamService.class.getDeclaredConstructor(StorageBackend.class,
                    StorageBackend.class, StorageBackend.class, StorageBackend.class, StorageBackend.class,
                    StorageBackend.class, StorageBackend.class, RegionResolver.class, boolean.class, Clock.class);
            constructor.setAccessible(true);
            // Account-aware stores, as production runs, so a key's account resolves as a verifier asks for it.
            return constructor.newInstance(AccountAwareStorageBackend.inMemory(ACCOUNT),
                    AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                    AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                    AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                    new RegionResolver("us-east-1", ACCOUNT), false, Clock.systemUTC());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to construct IamService test fixture", e);
        }
    }

    private static Credential session(String name, String accessKeyId) {
        return new Credential(name, accessKeyId, accessKeyId.toLowerCase() + "-secret-0123456789abcdef",
                accessKeyId.toLowerCase() + "-token");
    }
}
