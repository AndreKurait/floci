package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The credential floci-duck reads an object with for one SelectObjectContent, once S3 has authorized the request.
 *
 * <p>floci-duck reads the object itself, over Floci's S3 endpoint, so it needs a credential that endpoint accepts. On
 * AWS, S3 Select reads the object it was asked about as part of the one request, and nothing is checked again, so the
 * credential carries exactly that read: {@code s3:GetObject} on the object's ARN, in the account that owns the bucket,
 * pre-authorized ({@link IamService#registerPreAuthorizedSession}), for as long as the request runs. The caller's own
 * key is never sent: floci-duck is a backend, and a caller's long-term secret has no business leaving Floci.
 *
 * <p>Pre-authorized means floci-duck's read with the credential is not judged again, on its address or on any policy.
 * That is acceptable only because the caller's S3 Select request was already fully evaluated, including SourceIp and
 * SCPs, before the key is minted: {@code S3Controller} mints it only after S3, IAM and KMS have authorized the request.
 * So the grant reads only what was authorized: the version of the object the request read ({@link Snapshot}), and
 * the KMS key that version is encrypted with, which the request's {@code kms:Decrypt} was checked on. A read finding
 * another version, after a write replaced the object, is refused rather than judged.
 */
@ApplicationScoped
public class S3SelectReadGrants {

    /** How long a grant lasts at most; its holder ends it as soon as the select is answered. */
    static final Duration LIFETIME = Duration.ofMinutes(15);

    private static final String READ = "s3:GetObject";

    private final IamService iamService;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    @Inject
    public S3SelectReadGrants(IamService iamService) {
        this(iamService, Clock.systemUTC());
    }

    S3SelectReadGrants(IamService iamService, Clock clock) {
        this.iamService = iamService;
        this.clock = clock;
    }

    /**
     * A grant of {@code s3:GetObject} on {@code objectArn} alone, in {@code ownerAccount}, the bucket's owner, of the
     * version {@code snapshot} names.
     */
    public Grant grant(String ownerAccount, String objectArn, Snapshot snapshot) {
        String accessKeyId = "ASIA" + HexFormat.of().formatHex(bytes(8)).toUpperCase(Locale.ROOT);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(30));
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(48));
        String policy = JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                "Statement", List.of(Map.of("Effect", "Allow", "Action", READ, "Resource", objectArn))));
        // The snapshot is held before the session is accepted, and dropped after it is not, so no read with the
        // grant finds the session without the version it reads.
        snapshots.put(accessKeyId, Objects.requireNonNull(snapshot, "snapshot"));
        iamService.registerPreAuthorizedSession(ownerAccount, accessKeyId, secret, token,
                clock.instant().plus(LIFETIME), policy, READ, objectArn);
        return new Grant(new S3SelectService.DuckCredential(accessKeyId, secret, token), () -> {
            iamService.unregisterSession(ownerAccount, accessKeyId);
            snapshots.remove(accessKeyId);
        });
    }

    /** The version the grant {@code accessKeyId} reads, or empty for a key that is no grant held here. */
    public Optional<Snapshot> snapshot(String accessKeyId) {
        return accessKeyId == null ? Optional.empty() : Optional.ofNullable(snapshots.get(accessKeyId));
    }

    /** A credential needing no grant: {@code credential} as it is, which nothing has to end. */
    public static Grant ungranted(S3SelectService.DuckCredential credential) {
        return new Grant(credential, () -> { });
    }

    private byte[] bytes(int length) {
        byte[] bytes = new byte[length];
        random.nextBytes(bytes);
        return bytes;
    }

    /**
     * The version of the object a grant reads, as the request that minted it read it: its version id, its ETag, and
     * the KMS key it is encrypted with (null for none), which the request was authorized to decrypt.
     */
    public record Snapshot(String versionId, String eTag, String kmsKey) {

        /** {@code object} as S3 Select read it, encrypted with {@code kmsKey}. */
        public static Snapshot of(S3Object object, S3Service.NamedKmsKey kmsKey) {
            return new Snapshot(object.getVersionId(), object.getETag(), kmsKey == null ? null : kmsKey.name());
        }

        /**
         * Refuses a read with the grant that finds {@code object}, encrypted with {@code kmsKey}, unless it is this
         * version under this key: the read was authorized for this one alone.
         */
        public void require(S3Object object, S3Service.NamedKmsKey kmsKey) {
            if (!equals(of(object, kmsKey))) {
                throw new AwsException("AccessDenied", "Access Denied", 403);
            }
        }
    }

    /** A credential for floci-duck, ended when closed. */
    public record Grant(S3SelectService.DuckCredential credential, Runnable end) implements AutoCloseable {

        @Override
        public void close() {
            end.run();
        }
    }
}
