package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsLookupHelper;
import io.floci.aws.core.common.dns.DnsRecordSource;
import io.floci.aws.services.ec2.Ec2PrivateLinkService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.model.VpcEndpointDnsEntry;
import io.floci.aws.services.ec2.model.VpcEndpointServiceConfiguration;
import io.floci.aws.services.ec2.net.StartTimes;
import io.floci.core.lifecycle.Resettable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** Binds accepted consumer interfaces to frontend listeners owned by the authorized NLB. */
public class PrivateLinkFrontends implements DnsRecordSource, Resettable, AccountPurgeable {
    private final ElbV2VpcNetworkManager networks;
    private final Map<String, Interfaces> interfaces = new HashMap<>();
    private volatile Map<String, Record> records = Map.of();

    /** The interfaces of an endpoint, and the account it is in. */
    private record Interfaces(String account, List<String> ids) {}

    private record Record(String endpoint, ClientVpc owner, String zone, List<String> addresses) {}

    PrivateLinkFrontends(ElbV2VpcNetworkManager networks) {
        this.networks = networks;
    }

    public void reconcile(String account, VpcEndpoint endpoint, Ec2Service ec2, Ec2PrivateLinkService services) {
        long asked = System.nanoTime();
        synchronized (this) {
            reconcile(account, endpoint, ec2, services, System.nanoTime() - asked);
        }
    }

    private void reconcile(String account, VpcEndpoint endpoint, Ec2Service ec2, Ec2PrivateLinkService services,
                           long waited) {
        String id = endpoint.getVpcEndpointId();
        if (!networks.frontendsEnabled()) {
            return;
        }
        retire(id);
        if (!endpoint.accepted()) {
            return;
        }
        String region = endpoint.getRegion();
        Optional<VpcEndpointServiceConfiguration> service = services.visibleService(region, endpoint.getServiceName());
        if (service.isEmpty() || service.get().getNetworkLoadBalancerArns().isEmpty()) {
            return;
        }
        List<NetworkInterface> nodes = ec2.describeNetworkInterfaces(region, ec2.endpointNetworkInterfaceIds(endpoint), Map.of())
                .networkInterfaces();
        if (endpoint.getSubnetIds().isEmpty() || nodes.size() != endpoint.getSubnetIds().size()) {
            throw new IllegalStateException("PrivateLink endpoint lacks its subnet interfaces");
        }
        // Recorded first, so whatever a failure leaves behind is still retired by the next change or the deletion.
        interfaces.put(id, new Interfaces(account,
                nodes.stream().map(NetworkInterface::getNetworkInterfaceId).toList()));
        try {
            int index = 0;
            List<String> providers = service.get().getNetworkLoadBalancerArns();
            List<ElbV2VpcNetworkManager.Launch> launches = new ArrayList<>();
            for (NetworkInterface eni : nodes) {
                String provider = providers.get(index++ % providers.size());
                List<String> groups = eni.getGroups().stream().map(group -> group.getGroupId()).toList();
                launches.add(new ElbV2VpcNetworkManager.Launch(provider, eni, groups));
            }
            StartTimes.logged(id, launches.size(), waited, () -> {
                networks.attachPrivateLinks(account, region, launches);
                return null;
            });
            Map<String, Record> next = new HashMap<>(records);
            ClientVpc owner = new ClientVpc(account, region, endpoint.getVpcId());
            for (VpcEndpointDnsEntry entry : ec2.endpointDnsEntries(endpoint)) {
                List<String> addresses = nodes.stream()
                        .filter(eni -> !entry.dnsName().split("\\.", 2)[0].contains("-" + region)
                                || entry.dnsName().split("\\.", 2)[0].endsWith("-" + eni.getAvailabilityZone()))
                        .map(NetworkInterface::getPrivateIpAddress).toList();
                next.put(nameKey(entry.dnsName()), new Record(id, owner, entry.hostedZoneId(), addresses));
            }
            records = Map.copyOf(next);
        } catch (RuntimeException failure) {
            try {
                retire(id);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /** Runs a change of one interface's network process apart from the changes of the endpoints. */
    synchronized <T> T apart(Supplier<T> change) {
        return change.get();
    }

    private void retire(String id) {
        Map<String, Record> next = new HashMap<>(records);
        next.values().removeIf(record -> record.endpoint().equals(id));
        records = Map.copyOf(next);
        Interfaces held = interfaces.get(id);
        if (held != null) {
            networks.detachPrivateLinks(held.ids());
            interfaces.remove(id);
        }
    }

    @Override public synchronized void clear() {
        for (String id : List.copyOf(interfaces.keySet())) {
            retire(id);
        }
    }

    /** Retires the interfaces and the names of the account's endpoints. */
    @Override public synchronized void purgeAccount(String accountId) {
        AccountPurgeable.purgeEach(interfaces.entrySet().stream()
                .filter(endpoint -> accountId.equals(endpoint.getValue().account())).map(Map.Entry::getKey).toList(),
                this::retire);
    }

    private static String nameKey(String name) {
        return DnsLookupHelper.normalizeTarget(name).toLowerCase(Locale.ROOT);
    }

    @Override public Optional<DnsAnswer> resolveIpv4(String name) { return resolve(name, 1, null); }
    @Override public Optional<DnsAnswer> resolve(String name, int type, ClientVpc owner) {
        return resolveAliasTargetInVpc(name, null, type, owner);
    }
    @Override public Optional<DnsAnswer> resolveAuthoritative(String name, int type, ClientVpc owner) {
        return resolve(name, type, owner);
    }
    @Override public Optional<DnsAnswer> resolvePrivate(String name, int type, ClientVpc owner) {
        return resolve(name, type, owner);
    }
    @Override public Optional<DnsAnswer> resolveAliasTargetInVpc(String name, String zone, int type, ClientVpc owner) {
        Record record = records.get(nameKey(name));
        if (record == null) {
            return Optional.empty();
        }
        return Optional.of(type == 1 && record.owner().equals(owner) && (zone == null || record.zone().equals(zone))
                ? DnsAnswer.records(record.addresses(), 30) : DnsAnswer.noData());
    }
}
