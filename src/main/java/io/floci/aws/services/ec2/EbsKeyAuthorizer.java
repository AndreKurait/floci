package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.Optional;

/**
 * Decides whether an EBS volume or snapshot may use a KMS key: whether the {@link EbsKeyUser} has the permissions the
 * EBS and AWS KMS guides give for that use of it ("You must grant users permission to call the following actions in order
 * to use EBS encryption"), as the generated table holds them ({@link IamAuthorizedActions#volumeKey}), and whether the
 * key itself can be used: "When the KMS key is not usable [...] the volume creation or volume attachment fails". The
 * second holds with IAM enforcement off too.
 *
 * <p>It gives an answer rather than an error, since most of what it refuses fails later on AWS: "AWS authenticates the
 * KMS key asynchronously. Therefore, if you specify an ID, alias, or ARN that is not valid, the action can appear to
 * complete, but eventually fails". Why is logged, as no response says it.
 */
@ApplicationScoped
public class EbsKeyAuthorizer {

    private static final Logger LOG = Logger.getLogger(EbsKeyAuthorizer.class);

    /** The name of EBS's encryption context, whose value is the ID of a volume or a copied snapshot. */
    private static final String CONTEXT_KEY = "aws:ebs:id";
    /** The part of an attachment's grantee the table leaves to the request. */
    private static final String INSTANCE_ID = "<InstanceId>";

    private final ForwardedRequestAuthorizer forwarded;
    private final IamEnforcementFilter enforcement;
    private final IamService iam;
    private final KmsService kms;
    private final RegionResolver regionResolver;

    @Inject
    public EbsKeyAuthorizer(ForwardedRequestAuthorizer forwarded, IamEnforcementFilter enforcement, IamService iam,
                            KmsService kms, RegionResolver regionResolver) {
        this.forwarded = forwarded;
        this.enforcement = enforcement;
        this.iam = iam;
        this.kms = kms;
        this.regionResolver = regionResolver;
    }

    /**
     * Whether {@code user} may have {@code volume}, which holds its ID and key, made from {@code source}, null for an
     * empty one: the use of its own key, which a volume from an unencrypted snapshot needs more of, and that of the key
     * the snapshot is encrypted with.
     */
    boolean mayMake(EbsKeyUser user, Volume volume, Snapshot source) {
        boolean encrypts = source != null && !source.isEncrypted();
        return (source == null || mayRead(user, source)) && (!volume.isEncrypted()
                || allowed(user, encrypts ? "ec2:EncryptUnencryptedSnapshot" : "ec2:Encrypt", volume.getKmsKeyId(),
                        arn(volume.getRegion(), Ec2ResourceType.VOLUME, volume.getVolumeId()),
                        Map.of(CONTEXT_KEY, volume.getVolumeId())));
    }

    /**
     * Whether {@code user} may have {@code snapshot} decrypted: "A snapshot specified in the block device mapping for
     * the AMI is encrypted and you do not have permissions to access the KMS key for decryption". Its context holds the
     * ID of the volume it was made of, or its own where it is a copy.
     */
    boolean mayRead(EbsKeyUser user, Snapshot snapshot) {
        String volumeId = snapshot.getVolumeId();
        return !snapshot.isEncrypted() || allowed(user, "ec2:DecryptSnapshot", Ec2Service.snapshotKey(snapshot),
                arn(snapshot.getRegion(), Ec2ResourceType.SNAPSHOT, snapshot.getSnapshotId()),
                Map.of(CONTEXT_KEY, volumeId == null || Ec2Service.COPIED_SNAPSHOT_VOLUME_ID.equals(volumeId)
                        ? snapshot.getSnapshotId() : volumeId));
    }

    /** Whether {@code user} may have {@code copy}, a snapshot, encrypted with the key it holds. */
    boolean mayMakeCopy(EbsKeyUser user, Snapshot copy) {
        return !copy.isEncrypted() || allowed(user, "ec2:Encrypt", copy.getKmsKeyId(),
                arn(copy.getRegion(), Ec2ResourceType.SNAPSHOT, copy.getSnapshotId()),
                Map.of(CONTEXT_KEY, copy.getSnapshotId()));
    }

    /** Whether {@code user} may have the instance {@code instanceId} granted the use of {@code volume}'s key. */
    boolean mayAttach(EbsKeyUser user, Volume volume, String instanceId) {
        return !volume.isEncrypted() || allowed(user, "ec2:Attach", volume.getKmsKeyId(),
                arn(volume.getRegion(), Ec2ResourceType.VOLUME, volume.getVolumeId()),
                Map.of(CONTEXT_KEY, volume.getVolumeId(), INSTANCE_ID, instanceId));
    }

    private boolean allowed(EbsKeyUser user, String use, String key, String holderArn, Map<String, String> values) {
        Optional<String> refusal = refusal(user, use, key, holderArn, values);
        refusal.ifPresent(reason -> LOG.warnv("{0} may not use the KMS key {1} ({2}): {3}", holderArn, key, use, reason));
        return refusal.isEmpty();
    }

    private Optional<String> refusal(EbsKeyUser user, String use, String key, String holderArn,
                                     Map<String, String> values) {
        // Read with enforcement on alone, as reading a service-linked role makes it.
        Optional<Caller> caller = enforcement.enforces() ? user.caller(iam) : Optional.empty();
        if (caller.isPresent()) {
            Decision decision = forwarded.decide(caller.get(), IamAuthorizedActions.volumeKey(use), key, holderArn, values);
            if (decision instanceof Decision.Refused refused) {
                return Optional.of(refused.message());
            }
            if (decision instanceof Decision.NoSuchKey missing) {
                return Optional.of("Key '" + missing.name() + "' does not exist");
            }
        }
        AwsArnUtils.Arn holder = AwsArnUtils.parse(holderArn);
        if (AwsArnUtils.isArnFor(key, "kms") && !AwsArnUtils.parse(key).region().equals(holder.region())) {
            return Optional.of("The key is in another Region.");
        }
        return kms.dataKeyRefusal(key, holder.accountId(), holder.region()).map(refused -> refused.error().getMessage());
    }

    /**
     * The ARN of the volume or snapshot using a key, in the account it is of. A snapshot's own ARN names no account,
     * but its key is read in one.
     */
    private String arn(String region, Ec2ResourceType type, String id) {
        return regionResolver.buildArn("ec2", region, regionResolver.getAccountId(), type.resource(id));
    }
}
