package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.route53.model.ChangeInfo;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.HostedZoneSigning;
import io.floci.aws.services.route53.model.KeySigningKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * DNSSEC signing of public hosted zones: whether it is enabled, and the key-signing keys with the DNSKEY and DS records
 * of their KMS keys. Floci's DNS server signs no answer.
 */
@ApplicationScoped
public class Route53DnssecService {

    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_]{3,128}");
    private static final Set<String> STATUSES = Set.of(KeySigningKey.ACTIVE, KeySigningKey.INACTIVE);
    private static final int MAX_KEYS = 2;

    private final Route53Service zones;
    private final Route53SigningKeyAuthorizer signingKeys;

    @Inject
    public Route53DnssecService(Route53Service zones, Route53SigningKeyAuthorizer signingKeys) {
        this.zones = zones;
        this.signingKeys = signingKeys;
    }

    /** The key-signing key {@code name} of a hosted zone, with the change that made it. */
    public record CreatedKey(ChangeInfo change, HostedZone zone, KeySigningKey key) {
    }

    /** The status of a key-signing key and, where it needs action, why. */
    public record Health(String status, String message) {
    }

    public CreatedKey createKey(String hostedZoneId, String name, String kmsArn, String status, String callerReference,
                                Caller caller) {
        requireGiven("CallerReference", callerReference);
        requireGiven("KeyManagementServiceArn", kmsArn);
        if (name == null || !NAME.matcher(name).matches()) {
            throw new AwsException("InvalidKeySigningKeyName",
                    "The name of a key-signing key has 3 to 128 letters, numbers and underscores.", 400);
        }
        if (status == null || !STATUSES.contains(status)) {
            throw new AwsException("InvalidKeySigningKeyStatus",
                    "The status of a key-signing key can be set to ACTIVE or INACTIVE.", 400);
        }
        HostedZone zone = zones.getHostedZone(hostedZoneId);
        if (zone.isPrivateZone()) {
            throw new AwsException("InvalidInput", "DNSSEC signing is supported only for public hosted zones.", 400);
        }
        String publicKey = signingKeys.requireUsable(caller, "CreateKeySigningKey", kmsArn, hostedZoneId);
        String now = now();
        KeySigningKey created = new KeySigningKey(name, kmsArn, DnssecRecords.point(publicKey), status, now, now);
        ChangeInfo change = zones.changeSigning(hostedZoneId, signing -> {
            if (signing.keys().stream().anyMatch(key -> key.name().equals(name) || key.kmsArn().equals(kmsArn))) {
                throw new AwsException("KeySigningKeyAlreadyExists",
                        "The hosted zone has a key-signing key with this name or customer managed key already.", 409);
            }
            if (signing.keys().size() >= MAX_KEYS) {
                throw new AwsException("TooManyKeySigningKeys",
                        "A hosted zone can have " + MAX_KEYS + " key-signing keys. Remove one first.", 400);
            }
            List<KeySigningKey> keys = new ArrayList<>(signing.keys());
            keys.add(created);
            return new HostedZoneSigning(signing.enabled(), keys);
        });
        return new CreatedKey(change, zone, created);
    }

    public ChangeInfo activateKey(String hostedZoneId, String name, Caller caller) {
        KeySigningKey key = requireKey(signing(hostedZoneId), name);
        signingKeys.requireUsable(caller, "ActivateKeySigningKey", key.kmsArn(), hostedZoneId);
        return zones.changeSigning(hostedZoneId, signing -> withStatus(signing, name, KeySigningKey.ACTIVE));
    }

    public ChangeInfo deactivateKey(String hostedZoneId, String name) {
        String zoneName = zones.getHostedZone(hostedZoneId).getName();
        return zones.changeSigning(hostedZoneId, signing -> {
            KeySigningKey key = requireKey(signing, name);
            if (signing.enabled() && signing.keys().stream().noneMatch(other -> other.active() && other != key)) {
                throw new AwsException("KeySigningKeyInUse", "The key-signing key " + name
                        + " is the only active one of a hosted zone that DNSSEC signing is enabled for.", 400);
            }
            requireNotDelegatedTo(zoneName, List.of(key));
            return withStatus(signing, name, KeySigningKey.INACTIVE);
        });
    }

    public ChangeInfo deleteKey(String hostedZoneId, String name) {
        return zones.changeSigning(hostedZoneId, signing -> {
            KeySigningKey key = requireKey(signing, name);
            if (key.active()) {
                throw new AwsException("InvalidKeySigningKeyStatus",
                        "The key-signing key " + name + " is active. Deactivate it before you delete it.", 400);
            }
            return new HostedZoneSigning(signing.enabled(),
                    signing.keys().stream().filter(other -> other != key).toList());
        });
    }

    public ChangeInfo enable(String hostedZoneId, Caller caller) {
        List<KeySigningKey> keys = signing(hostedZoneId).keys();
        requireAnyKey(keys);
        for (KeySigningKey key : keys) {
            if (key.active()) {
                signingKeys.requireUsable(caller, "EnableHostedZoneDNSSEC", key.kmsArn(), hostedZoneId);
            }
        }
        return zones.changeSigning(hostedZoneId, signing -> {
            List<KeySigningKey> signs = signing.keys().stream().filter(KeySigningKey::active).toList();
            if (signs.isEmpty()) {
                throw new AwsException("KeySigningKeyWithActiveStatusNotFound",
                        "The hosted zone has no key-signing key with the status ACTIVE.", 400);
            }
            if (!keys.containsAll(signs)) {
                throw new AwsException("ConcurrentModification",
                        "Another request changed a key-signing key of the hosted zone. Retry the request.", 400);
            }
            return new HostedZoneSigning(true, signing.keys());
        });
    }

    public ChangeInfo disable(String hostedZoneId) {
        String zoneName = zones.getHostedZone(hostedZoneId).getName();
        return zones.changeSigning(hostedZoneId, signing -> {
            requireAnyKey(signing.keys());
            requireNotDelegatedTo(zoneName, signing.keys());
            return new HostedZoneSigning(false, signing.keys());
        });
    }

    public HostedZoneSigning signing(String hostedZoneId) {
        return Route53Service.signingOf(zones.getHostedZone(hostedZoneId));
    }

    public Optional<KeySigningKey> findKey(String hostedZoneId, String name) {
        return signing(hostedZoneId).keys().stream().filter(key -> key.name().equals(name)).findFirst();
    }

    /** The status of a key-signing key: one that signs needs action once its customer managed key can't be used. */
    public Health healthOf(String hostedZoneId, KeySigningKey key) {
        return key.active() ? signingKeys.refusal(key.kmsArn(), hostedZoneId)
                .map(reason -> new Health("ACTION_NEEDED", reason)).orElse(new Health(key.status(), null))
                : new Health(key.status(), null);
    }

    /** Puts back a key-signing key that a stack's update changed, as it was checked when it was first set. */
    public void restoreKey(String hostedZoneId, KeySigningKey held) {
        zones.changeSigning(hostedZoneId, signing -> new HostedZoneSigning(signing.enabled(), signing.keys().stream()
                .map(key -> key.name().equals(held.name()) ? held : key).toList()));
    }

    private static HostedZoneSigning withStatus(HostedZoneSigning signing, String name, String status) {
        requireKey(signing, name);
        String now = now();
        return new HostedZoneSigning(signing.enabled(), signing.keys().stream()
                .map(key -> key.name().equals(name) && !key.status().equals(status) ? key.withStatus(status, now) : key)
                .toList());
    }

    private static KeySigningKey requireKey(HostedZoneSigning signing, String name) {
        return signing.keys().stream().filter(key -> key.name().equals(name)).findFirst()
                .orElseThrow(() -> new AwsException("NoSuchKeySigningKey",
                        "The hosted zone has no key-signing key with the name " + name + ".", 404));
    }

    private static void requireAnyKey(List<KeySigningKey> keys) {
        if (keys.isEmpty()) {
            throw new AwsException("DNSSECNotFound", "The hosted zone doesn't have any DNSSEC resources.", 400);
        }
    }

    /** A resolver that follows the DS record to a key that no longer signs takes every answer for a forged one. */
    private void requireNotDelegatedTo(String zoneName, List<KeySigningKey> keys) {
        List<String> parent = zones.parentDsRecords(zoneName);
        for (KeySigningKey key : keys) {
            String ds = DnssecRecords.of(zoneName, key.publicKey()).ds();
            if (parent.stream().anyMatch(value -> ds.equalsIgnoreCase(value.strip().replaceAll("\\s+", " ")))) {
                throw new AwsException("KeySigningKeyInParentDSRecord",
                        "The key-signing key " + key.name() + " is specified in a DS record of the parent zone.", 400);
            }
        }
    }

    private static void requireGiven(String member, String value) {
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidInput", member + " is required.", 400);
        }
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }
}
