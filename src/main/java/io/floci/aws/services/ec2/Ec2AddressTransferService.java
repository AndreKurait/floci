package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.AddressTransfer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Elastic IPs handed from one account to another in the same Region, by the EC2 user guide's
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/transfer-EIPs-intro-ec2.html">two-step handshake</a>:
 * the owner offers the address, and the account it names takes it over.
 */
@ApplicationScoped
public class Ec2AddressTransferService {

    /** "the transfer accounts have seven days to accept the Elastic IP address transfer" */
    private static final Duration OFFER = Duration.ofDays(7);
    /** "Accepted transfers are visible to the source account for 14 days after the transfers have been accepted." */
    private static final Duration SHOWN_ONCE_ACCEPTED = Duration.ofDays(14);
    private static final String AMAZON_POOL = "amazon";
    private static final Pattern ACCOUNT_ID = Pattern.compile("[0-9]{12}");

    private final AccountAwareStorageBackend<AddressTransfer> transfers;
    private final Ec2Service ec2;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public Ec2AddressTransferService(StorageFactory storage, Ec2Service ec2, RegionResolver regionResolver,
                                     Clock clock) {
        this(storage.create("ec2", "ec2-address-transfers.json", new TypeReference<Map<String, AddressTransfer>>() { }),
                ec2, regionResolver, clock);
    }

    Ec2AddressTransferService(AccountAwareStorageBackend<AddressTransfer> transfers, Ec2Service ec2,
                              RegionResolver regionResolver, Clock clock) {
        this.transfers = transfers;
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /** Offers the address to {@code transferAccountId}; an offer made again names the new account alone. */
    public synchronized AddressTransfer enable(String region, String allocationId, String transferAccountId) {
        if (!ACCOUNT_ID.matcher(transferAccountId).matches()
                || transferAccountId.equals(regionResolver.getAccountId())) {
            throw new AwsException("InvalidParameterValue", "Value (" + transferAccountId
                    + ") for parameter TransferAccountId is invalid. It must be the ID of another account.", 400);
        }
        Address address = addressOf(region, allocationId);
        if (!AMAZON_POOL.equals(address.getPublicIpv4Pool()) || address.getServiceManaged() != null) {
            throw new AwsException("OperationNotPermitted", "The Elastic IP address '" + address.getPublicIp()
                    + "' cannot be transferred: it is not from Amazon's pool of public IPv4 addresses.", 400);
        }
        AddressTransfer offer = new AddressTransfer(region, allocationId, address.getPublicIp(), transferAccountId,
                clock.instant().plus(OFFER), null);
        transfers.put(key(region, allocationId), offer);
        return offer;
    }

    /** Takes the offer of the address back, or says that there is none, which is the same to the caller. */
    public synchronized AddressTransfer disable(String region, String allocationId) {
        Address address = addressOf(region, allocationId);
        String key = key(region, allocationId);
        AddressTransfer offer = transfers.get(key).filter(this::isPending).orElseGet(() ->
                new AddressTransfer(region, allocationId, address.getPublicIp(), null, null, null));
        transfers.delete(key);
        return offer;
    }

    /** The account's offers that still stand and those accepted lately, all of the Region or those of the IDs. */
    public List<AddressTransfer> describe(String region, List<String> allocationIds) {
        List<AddressTransfer> shown = transfers.scan(key -> key.startsWith(key(region, ""))).stream()
                .filter(transfer -> transfer.acceptedAt() == null ? isPending(transfer)
                        && ec2.hasAddress(region, transfer.allocationId())
                        : clock.instant().isBefore(transfer.acceptedAt().plus(SHOWN_ONCE_ACCEPTED)))
                .toList();
        if (allocationIds.isEmpty()) {
            return shown;
        }
        List<AddressTransfer> named = shown.stream()
                .filter(transfer -> allocationIds.contains(transfer.allocationId())).toList();
        allocationIds.stream()
                .filter(id -> named.stream().noneMatch(transfer -> transfer.allocationId().equals(id)))
                .forEach(id -> ec2.addressOf(region, id));
        return named;
    }

    /**
     * Takes over the address that another account offers the caller's. It keeps its allocation ID, as the AWS CLI's
     * examples of both sides show one, and none of its tags.
     */
    public synchronized AddressTransfer accept(String region, String publicIp) {
        Ec2Service.requireAddressForm(publicIp);
        AccountEntry<AddressTransfer> offered = offered(region, publicIp).orElseThrow(() -> noOffer(publicIp));
        AddressTransfer accepted = offered.value().acceptedAt(clock.instant());
        ec2.handOverAddress(region, offered.accountId(), accepted.allocationId(), accepted.transferAccountId(),
                () -> noOffer(publicIp),
                () -> AccountAwareStorageBackend.putInRecordAccount(transfers, offered.accountId(), offered.key(),
                        accepted));
        return accepted;
    }

    /** The allocation ID of the address that another account offers the caller's, which an acceptance acts on. */
    Optional<String> offeredAllocation(String region, String publicIp) {
        return offered(region, publicIp).map(offer -> offer.value().allocationId());
    }

    private Optional<AccountEntry<AddressTransfer>> offered(String region, String publicIp) {
        String recipient = regionResolver.getAccountId();
        return AccountAwareStorageBackend.entriesOnceInEveryAccount(transfers,
                        regionResolver.getDefaultAccountId(), key -> key.startsWith(key(region, ""))).stream()
                .filter(entry -> publicIp.equals(entry.value().publicIp())
                        && recipient.equals(entry.value().transferAccountId()) && isPending(entry.value())
                        && ec2.hasAddress(entry.accountId(), region, entry.value().allocationId()))
                .findFirst();
    }

    private static AwsException noOffer(String publicIp) {
        return new AwsException("InvalidAddress.NotFound",
                "The Elastic IP address '" + publicIp + "' does not exist or is not available.", 400);
    }

    private Address addressOf(String region, String allocationId) {
        if (!ec2.hasAddress(region, allocationId)) {
            throw new AwsException("InvalidElasticIpID.NotFound",
                    "The allocation ID '" + allocationId + "' does not exist", 400);
        }
        return ec2.addressOf(region, allocationId);
    }

    private boolean isPending(AddressTransfer transfer) {
        Instant expires = transfer.expiresAt();
        return transfer.acceptedAt() == null && expires != null && clock.instant().isBefore(expires);
    }

    private static String key(String region, String allocationId) {
        return region + "::" + allocationId;
    }
}
