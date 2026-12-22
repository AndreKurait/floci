package io.floci.aws.services.elbv2;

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
import io.floci.core.lifecycle.Resettable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** Binds accepted consumer interfaces to frontend listeners owned by the authorized NLB. */
public class PrivateLinkFrontends implements DnsRecordSource, Resettable {
    private final ElbV2VpcNetworkManager networks;
    private final Map<String, List<String>> interfaces = new HashMap<>();
    private volatile Map<String, Record> records = Map.of();

    private record Record(String endpoint, ClientVpc owner, String zone, List<String> addresses) {}

    PrivateLinkFrontends(ElbV2VpcNetworkManager networks) {
        this.networks = networks;
    }

    public synchronized void reconcile(String account, VpcEndpoint endpoint, Ec2Service ec2, Ec2PrivateLinkService services) {
        String id = endpoint.getVpcEndpointId();
        if (!networks.frontendsEnabled()) {
            return;
        }
        retire(id);
        if (!"available".equals(endpoint.getState())) {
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
        List<String> started = Collections.synchronizedList(new ArrayList<>());
        interfaces.put(id, started);
        try {
            int index = 0;
            List<String> providers = service.get().getNetworkLoadBalancerArns();
            List<Supplier<Boolean>> launches = new ArrayList<>();
            for (NetworkInterface eni : nodes) {
                String provider = providers.get(index++ % providers.size());
                List<String> groups = eni.getGroups().stream().map(group -> group.getGroupId()).toList();
                launches.add(() -> {
                    networks.attachPrivateLink(account, region, provider, eni, groups);
                    return started.add(eni.getNetworkInterfaceId());
                });
            }
            ElbV2VpcNetworkManager.together(account, region, launches);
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
            retire(id);
            throw failure;
        }
    }

    private void retire(String id) {
        Map<String, Record> next = new HashMap<>(records);
        next.values().removeIf(record -> record.endpoint().equals(id));
        records = Map.copyOf(next);
        List<String> held = interfaces.get(id);
        if (held != null) {
            for (String eni : List.copyOf(held)) {
                networks.detachPrivateLink(eni);
                held.remove(eni);
            }
            interfaces.remove(id);
        }
    }

    @Override public synchronized void clear() {
        for (String id : List.copyOf(interfaces.keySet())) {
            retire(id);
        }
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
