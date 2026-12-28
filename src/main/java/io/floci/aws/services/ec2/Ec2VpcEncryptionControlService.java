package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.AccountVpcEncryptionControl;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcEncryptionControl;
import io.floci.aws.services.ec2.model.VpcEncryptionExclusion;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.services.ec2.model.VpcPeeringConnectionVpcInfo;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;
import static io.floci.aws.services.ec2.model.VpcEncryptionControl.ENFORCE;
import static io.floci.aws.services.ec2.model.VpcEncryptionControl.MONITOR;

/**
 * The encryption controls of VPCs, at most one each, and the control an account asks for in all its VPCs of a Region.
 * A VPC moves to enforce mode only while it holds nothing that may send unencrypted traffic but what is excluded.
 * No traffic is encrypted or dropped by it, and a resource made in an enforcing VPC later is not refused: it is one
 * of the {@link #blockers} from then on. A control goes with its VPC.
 */
@ApplicationScoped
public class Ec2VpcEncryptionControlService implements Ec2TaggableResourceProvider, VpcDependencyProvider {

    private static final String ID_PREFIX = "vpcec-";
    public static final String ENABLE = "enable";
    private static final String DISABLE = "disable";
    private static final Set<String> EXCLUSION_VALUES = Set.of(ENABLE, DISABLE);
    private static final List<String> ACCOUNT_MODES = List.of(AccountVpcEncryptionControl.UNMANAGED,
            AccountVpcEncryptionControl.ATTEMPT_MONITOR, AccountVpcEncryptionControl.ATTEMPT_ENFORCE);

    /** By the VPC, so that it has one at most. */
    private final StorageBackend<String, VpcEncryptionControl> controls;
    /** By Region. */
    private final StorageBackend<String, AccountVpcEncryptionControl> accountControls;
    private final Ec2Service ec2;
    private final RegionResolver regionResolver;
    private final Instance<VpcDependencyProvider> providers;
    private final Clock clock;

    @Inject
    public Ec2VpcEncryptionControlService(StorageFactory storageFactory, Ec2Service ec2, RegionResolver regionResolver,
                                          Instance<VpcDependencyProvider> providers, Clock clock) {
        this(storageFactory.create("ec2", "ec2-vpc-encryption-controls.json",
                        new TypeReference<Map<String, VpcEncryptionControl>>() {}),
                storageFactory.create("ec2", "ec2-account-vpc-encryption-controls.json",
                        new TypeReference<Map<String, AccountVpcEncryptionControl>>() {}),
                ec2, regionResolver, providers, clock);
    }

    Ec2VpcEncryptionControlService(StorageBackend<String, VpcEncryptionControl> controls,
                                   StorageBackend<String, AccountVpcEncryptionControl> accountControls, Ec2Service ec2,
                                   RegionResolver regionResolver, Instance<VpcDependencyProvider> providers,
                                   Clock clock) {
        this.controls = controls;
        this.accountControls = accountControls;
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
        this.providers = providers;
        this.clock = clock;
    }

    /**
     * What a request asks of a VPC's control. {@code mode} is null when it leaves the mode, and {@code exclusions}
     * holds only those it names, each with {@code enable} or {@code disable}.
     */
    public record Settings(String mode, Map<VpcEncryptionExclusion, String> exclusions) {

        private void requireKnownValues() {
            if (mode != null && !MONITOR.equals(mode) && !ENFORCE.equals(mode)) {
                throw invalid("Mode must be one of: [enforce, monitor]");
            }
            if (!EXCLUSION_VALUES.containsAll(exclusions.values())) {
                throw invalid("Exclusions must be one of: [enable, disable]");
            }
        }

        private void requireNoneEnabledIn(String wantedMode) {
            if (MONITOR.equals(wantedMode) && exclusions.containsValue(ENABLE)) {
                throw invalid("Exclusions cannot be enabled in monitor mode.");
            }
        }

        /** {@code held} with those the request enables, without those it disables. */
        private Set<VpcEncryptionExclusion> over(Set<VpcEncryptionExclusion> held) {
            Set<VpcEncryptionExclusion> all = EnumSet.noneOf(VpcEncryptionExclusion.class);
            all.addAll(held);
            exclusions.forEach((exclusion, value) -> {
                if (ENABLE.equals(value)) {
                    all.add(exclusion);
                } else {
                    all.remove(exclusion);
                }
            });
            return all;
        }
    }

    /** Refuses what CreateVpc does not take as its {@code VpcEncryptionControl}, before there is a VPC. */
    public static void requireValidForNewVpc(Settings settings) {
        settings.requireKnownValues();
        if (settings.mode() == null) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter VpcEncryptionControl.Mode", 400);
        }
        settings.requireNoneEnabledIn(settings.mode());
    }

    /**
     * Gives a VPC that was just made the control its request asked for, with the VPC's own tags. Without
     * {@code settings} it gets one only in an account that asks for one in all its VPCs.
     */
    public synchronized Optional<VpcEncryptionControl> startVpc(String region, String vpcId, Settings settings,
                                                                 List<Tag> tags) {
        String mode;
        Set<VpcEncryptionExclusion> exclusions;
        if (settings != null) {
            requireValidForNewVpc(settings);
            mode = settings.mode();
            exclusions = settings.over(Set.of());
        } else {
            AccountVpcEncryptionControl account = accountControl(region);
            if (AccountVpcEncryptionControl.UNMANAGED.equals(account.mode())) {
                return Optional.empty();
            }
            mode = modeAskedBy(account);
            exclusions = ENFORCE.equals(mode) ? account.exclusions() : Set.of();
        }
        return Optional.of(store(region, vpcId, tags,
                VpcEncryptionControl.monitoring(ID_PREFIX + randomHex(17), vpcId).changed(mode, exclusions)));
    }

    public synchronized VpcEncryptionControl create(String region, String vpcId, List<Tag> tags) {
        return store(region, vpcId, tags, VpcEncryptionControl.monitoring(ID_PREFIX + randomHex(17), vpcId));
    }

    private VpcEncryptionControl store(String region, String vpcId, List<Tag> tags, VpcEncryptionControl created) {
        return ec2.supplyWithSubnetReferencesHeld(region, () -> {
            ec2.requireVpc(region, vpcId);
            String key = key(region, vpcId);
            if (controls.get(key).isPresent()) {
                throw invalid("Vpc Encryption Control resource already exists for this VPC.");
            }
            controls.put(key, created);
            Ec2VpnGatewayService.tagOrForget(ec2, region, created.vpcEncryptionControlId(), tags,
                    () -> controls.delete(key));
            return created;
        });
    }

    /**
     * Changes the mode, the exclusions or both; what the request leaves out stays, but monitor mode has no exclusions.
     * A change that the resources of the VPC do not allow is not refused: the control stays as it is, in a failed
     * state that names them.
     */
    public synchronized VpcEncryptionControl modify(String region, String vpcEncryptionControlId, Settings settings) {
        settings.requireKnownValues();
        VpcEncryptionControl held = require(region, vpcEncryptionControlId);
        String mode = settings.mode() == null ? held.mode() : settings.mode();
        settings.requireNoneEnabledIn(mode);
        return change(region, held, mode, settings.over(held.exclusions()));
    }

    private VpcEncryptionControl change(String region, VpcEncryptionControl held, String mode,
                                        Set<VpcEncryptionExclusion> wanted) {
        Set<VpcEncryptionExclusion> exclusions = MONITOR.equals(mode) ? Set.of() : wanted;
        // Read before EC2's lock, under which no other service is to be waited for.
        List<String> inTheWay = MONITOR.equals(mode)
                ? held.isEnforced() ? peersThatNeedItEnforced(region, held) : List.of()
                : blockers(region, held.vpcId(), exclusions).stream().map(VpcEncryptionBlocker::id).toList();
        VpcEncryptionControl changed = inTheWay.isEmpty() ? held.changed(mode, exclusions)
                : held.failed(mode, (MONITOR.equals(mode)
                        ? "Peered VPCs in enforce mode need a peering exclusion first: "
                        : "Resources that do not enforce encryption in transit are neither excluded nor removed: ")
                        + String.join(", ", inTheWay));
        return ec2.supplyWithSubnetReferencesHeld(region, () -> {
            require(region, held.vpcEncryptionControlId());
            controls.put(key(region, held.vpcId()), changed);
            return changed;
        });
    }

    public synchronized VpcEncryptionControl delete(String region, String vpcEncryptionControlId) {
        return ec2.supplyWithSubnetReferencesHeld(region, () -> {
            VpcEncryptionControl held = require(region, vpcEncryptionControlId);
            ec2.removeTags(region, vpcEncryptionControlId);
            controls.delete(key(region, held.vpcId()));
            return held;
        });
    }

    /** Puts back what {@link #describe} gave for a control before a change, or nothing once the control is gone. */
    public synchronized void restore(String region, VpcEncryptionControl before) {
        ec2.supplyWithSubnetReferencesHeld(region, () -> {
            require(region, before.vpcEncryptionControlId());
            controls.put(key(region, before.vpcId()), before);
            return before;
        });
    }

    /** All controls of the Region, or those named and of the VPCs named; an unknown id of either fails the call. */
    public List<VpcEncryptionControl> describe(String region, List<String> ids, List<String> vpcIds) {
        vpcIds.forEach(vpcId -> ec2.requireVpc(region, vpcId));
        List<VpcEncryptionControl> all = controls.scan(key -> key.startsWith(key(region, ""))).stream()
                .sorted(Comparator.comparing(VpcEncryptionControl::vpcEncryptionControlId)).toList();
        Set<String> known = all.stream().map(VpcEncryptionControl::vpcEncryptionControlId).collect(Collectors.toSet());
        if (!known.containsAll(ids)) {
            throw new AwsException("InvalidVpcEncryptionControlId.NotFound",
                    "One or more of the VpcEncryptionControlIds provided do not exist", 400);
        }
        return all.stream().filter(control -> ids.isEmpty() || ids.contains(control.vpcEncryptionControlId()))
                .filter(control -> vpcIds.isEmpty() || vpcIds.contains(control.vpcId())).toList();
    }

    public Optional<VpcEncryptionControl> ofVpc(String region, String vpcId) {
        return controls.get(key(region, vpcId));
    }

    public AccountVpcEncryptionControl accountControl(String region) {
        return accountControls.get(region).orElseGet(AccountVpcEncryptionControl::unset);
    }

    /**
     * Sets what the account asks for in its VPCs of the Region and changes each of them to it. A VPC that cannot be
     * changed keeps what it has, which the account's state then tells of.
     */
    public synchronized AccountVpcEncryptionControl modifyAccount(String region, Settings settings) {
        if (settings.mode() != null && !ACCOUNT_MODES.contains(settings.mode())) {
            throw invalid("Value (" + settings.mode() + ") for parameter mode is invalid. Must be one of: "
                    + String.join(", ", ACCOUNT_MODES));
        }
        settings.exclusions().forEach((exclusion, value) -> {
            if (!EXCLUSION_VALUES.contains(value)) {
                throw invalid("Value (" + value + ") for parameter " + exclusion.element()
                        + " is invalid. Must be one of: enable, disable");
            }
        });
        AccountVpcEncryptionControl held = accountControl(region);
        if (settings.mode() == null && settings.exclusions().isEmpty()) {
            return held;
        }
        AccountVpcEncryptionControl wanted = new AccountVpcEncryptionControl(
                settings.mode() == null ? held.mode() : settings.mode(), AccountVpcEncryptionControl.DEFAULT_STATE,
                settings.over(held.exclusions()), clock.instant());
        AccountVpcEncryptionControl reached = AccountVpcEncryptionControl.UNMANAGED.equals(wanted.mode()) ? wanted
                : new AccountVpcEncryptionControl(wanted.mode(), changeEveryVpc(region, wanted), wanted.exclusions(),
                        wanted.lastUpdateTimestamp());
        accountControls.put(region, reached);
        return reached;
    }

    private String changeEveryVpc(String region, AccountVpcEncryptionControl account) {
        List<Vpc> vpcs = ec2.describeVpcs(region, List.of(), Map.of());
        long failed = vpcs.stream()
                .map(vpc -> change(region, ofVpc(region, vpc.getVpcId())
                        .orElseGet(() -> create(region, vpc.getVpcId(), List.of())), modeAskedBy(account),
                        account.exclusions()))
                .filter(VpcEncryptionControl::isFailed).count();
        if (failed == 0) {
            return "transitions-successful";
        }
        return failed == vpcs.size() ? "transitions-failed" : "transitions-partially-successful";
    }

    private static String modeAskedBy(AccountVpcEncryptionControl account) {
        return AccountVpcEncryptionControl.ATTEMPT_ENFORCE.equals(account.mode()) ? ENFORCE : MONITOR;
    }

    /** What keeps the VPC from enforcing encryption, or what may send unencrypted traffic in one that does. */
    public List<VpcEncryptionBlocker> blockers(String region, String vpcId) {
        ec2.requireVpc(region, vpcId);
        return blockers(region, vpcId, ofVpc(region, vpcId).map(VpcEncryptionControl::exclusions).orElse(Set.of()));
    }

    private List<VpcEncryptionBlocker> blockers(String region, String vpcId, Set<VpcEncryptionExclusion> excluded) {
        List<VpcEncryptionBlocker> all = new ArrayList<>(ec2.encryptionBlockers(region, vpcId));
        peerings(region, vpcId).filter(peering -> !peerEnforcesWithoutExclusions(region, peering, vpcId))
                .forEach(peering -> all.add(new VpcEncryptionBlocker(peering.getVpcPeeringConnectionId(),
                        Ec2ResourceType.VPC_PEERING_CONNECTION.typeName(),
                        "Peering with a VPC that does not enforce encryption without exclusions",
                        VpcEncryptionExclusion.VPC_PEERING)));
        if (providers != null) {
            providers.forEach(provider -> all.addAll(provider.encryptionBlockers(region, vpcId)));
        }
        return all.stream().filter(blocker -> blocker.exclusion() == null || !excluded.contains(blocker.exclusion()))
                .sorted(Comparator.comparing(VpcEncryptionBlocker::id)).toList();
    }

    private Stream<VpcPeeringConnection> peerings(String region, String vpcId) {
        return ec2.describeVpcPeeringConnections(region, List.of(), Map.of("status-code", List.of("active"))).stream()
                .filter(peering -> isSide(peering.getRequesterVpcInfo(), region, vpcId)
                        || isSide(peering.getAccepterVpcInfo(), region, vpcId));
    }

    private boolean isSide(VpcPeeringConnectionVpcInfo side, String region, String vpcId) {
        return vpcId.equals(side.getVpcId()) && region.equals(side.getRegion())
                && regionResolver.getAccountId().equals(side.getOwnerId());
    }

    /** The control of the VPC at the other end, whoever has it; empty also for one in another Region. */
    private Optional<VpcEncryptionControl> peer(String region, VpcPeeringConnection peering, String vpcId) {
        VpcPeeringConnectionVpcInfo other = isSide(peering.getRequesterVpcInfo(), region, vpcId)
                ? peering.getAccepterVpcInfo() : peering.getRequesterVpcInfo();
        return region.equals(other.getRegion())
                ? AccountAwareStorageBackend.getInAccount(controls, other.getOwnerId(), key(region, other.getVpcId()))
                : Optional.empty();
    }

    private boolean peerEnforcesWithoutExclusions(String region, VpcPeeringConnection peering, String vpcId) {
        return peer(region, peering, vpcId)
                .filter(other -> other.isEnforced() && other.exclusions().isEmpty()).isPresent();
    }

    /** The enforcing VPCs that are peered with this one and rely on it to enforce encryption too. */
    private List<String> peersThatNeedItEnforced(String region, VpcEncryptionControl held) {
        if (held.exclusions().contains(VpcEncryptionExclusion.VPC_PEERING)) {
            return List.of();
        }
        return peerings(region, held.vpcId()).map(peering -> peer(region, peering, held.vpcId()))
                .flatMap(Optional::stream)
                .filter(other -> other.isEnforced()
                        && !other.exclusions().contains(VpcEncryptionExclusion.VPC_PEERING))
                .map(VpcEncryptionControl::vpcId).sorted().toList();
    }

    @Override
    public String resourceIdPrefix() {
        return "vpcec";
    }

    @Override
    public void requireResource(String region, String resourceId) {
        require(region, resourceId);
    }

    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return false;
    }

    /** A VPC is deleted with its control. */
    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return false;
    }

    @Override
    public void vpcDeleted(String region, String vpcId) {
        ofVpc(region, vpcId).ifPresent(control -> {
            ec2.removeTags(region, control.vpcEncryptionControlId());
            controls.delete(key(region, vpcId));
        });
    }

    private VpcEncryptionControl require(String region, String vpcEncryptionControlId) {
        return controls.scan(key -> key.startsWith(key(region, ""))).stream()
                .filter(control -> control.vpcEncryptionControlId().equals(vpcEncryptionControlId)).findFirst()
                .orElseThrow(() -> new AwsException("InvalidVpcEncryptionControlId.NotFound",
                        "The vpc-encryption-control ID '" + vpcEncryptionControlId + "' does not exist", 400));
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    private static String key(String region, String vpcId) {
        return region + "::" + vpcId;
    }
}
