package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.AddressTransfer;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static io.floci.aws.services.ec2.Ec2QueryHandler.checkDryRun;
import static io.floci.aws.services.ec2.Ec2QueryHandler.requiredParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.intParam;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;

/** The wire shapes of the Elastic IP transfer operations, reached through {@link Ec2QueryHandler}. */
class Ec2AddressTransferHandler {

    private static final int LEAST_RESULTS = 5;
    private static final int MOST_RESULTS = 1000;

    private final Ec2AddressTransferService transfers;
    private final Function<Instant, String> time;

    Ec2AddressTransferHandler(Ec2AddressTransferService transfers, Function<Instant, String> time) {
        this.transfers = transfers;
        this.time = time;
    }

    Response enable(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "AllocationId", "TransferAccountId");
        return answer("EnableAddressTransfer", "pending", transfers.enable(region, requiredParam(p, "AllocationId"),
                requiredParam(p, "TransferAccountId")));
    }

    Response disable(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p, "AllocationId");
        return answer("DisableAddressTransfer", "disabled",
                transfers.disable(region, requiredParam(p, "AllocationId")));
    }

    /** @param tag puts the request's tags on the address, given the Region and the allocation ID */
    Response accept(MultivaluedMap<String, String> p, String region, BiConsumer<String, String> tag) {
        checkDryRun(p, "Address");
        AddressTransfer accepted = transfers.accept(region, requiredParam(p, "Address"));
        tag.accept(region, accepted.allocationId());
        return answer("AcceptAddressTransfer", "accepted", accepted);
    }

    Response describe(MultivaluedMap<String, String> p, String region) {
        checkDryRun(p);
        Integer maxResults = intParam(p, "MaxResults");
        if (maxResults != null && (maxResults < LEAST_RESULTS || maxResults > MOST_RESULTS)) {
            throw new AwsException("InvalidMaxResults", "Value (" + maxResults + ") for parameter MaxResults is "
                    + "invalid. It must be from " + LEAST_RESULTS + " to " + MOST_RESULTS + ".", 400);
        }
        List<AddressTransfer> all = transfers.describe(region, getList(p, "AllocationId")).stream()
                .sorted(Comparator.comparing(AddressTransfer::allocationId)).toList();
        PaginatedResult<AddressTransfer> page = Pagination.paginate(all, AddressTransfer::allocationId, maxResults,
                p.getFirst("NextToken"), MOST_RESULTS, "InvalidParameterValue");
        XmlBuilder xml = startResponse("DescribeAddressTransfers").start("addressTransferSet");
        for (AddressTransfer transfer : page.items()) {
            transfer(xml.start("item"), transfer.acceptedAt() == null ? "pending" : "accepted", transfer).end("item");
        }
        return endResponse(xml.end("addressTransferSet").elem("nextToken", page.nextToken()),
                "DescribeAddressTransfers");
    }

    private Response answer(String action, String status, AddressTransfer transfer) {
        return endResponse(transfer(startResponse(action).start("addressTransfer"), status, transfer)
                .end("addressTransfer"), action);
    }

    private XmlBuilder transfer(XmlBuilder xml, String status, AddressTransfer transfer) {
        return xml.elem("publicIp", transfer.publicIp())
                .elem("allocationId", transfer.allocationId())
                .elem("transferAccountId", transfer.transferAccountId())
                .elem("transferOfferExpirationTimestamp",
                        transfer.expiresAt() == null ? null : time.apply(transfer.expiresAt()))
                .elem("transferOfferAcceptedTimestamp",
                        transfer.acceptedAt() == null ? null : time.apply(transfer.acceptedAt()))
                .elem("addressTransferStatus", status);
    }
}
