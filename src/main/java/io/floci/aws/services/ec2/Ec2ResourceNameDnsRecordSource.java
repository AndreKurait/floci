package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsRecord;
import io.floci.aws.core.common.dns.DnsRecordSource;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.LaunchTemplateData.PrivateDnsNameOptions;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Answers for the resource name of an instance ({@code i-0123456789abcdef0.ec2.internal}) in its own VPC: its private
 * IPv4 address and its IPv6 address, each where the instance's options have it answered.
 */
@ApplicationScoped
public class Ec2ResourceNameDnsRecordSource implements DnsRecordSource {

    private static final int A = 1;
    private static final int AAAA = 28;

    private final Ec2Service ec2;

    public Ec2ResourceNameDnsRecordSource(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    /** Outside a VPC an instance has no such name. */
    @Override
    public Optional<DnsAnswer> resolveIpv4(String name) {
        return Optional.empty();
    }

    @Override
    public Optional<DnsAnswer> resolve(String name, int type, ClientVpc origin) {
        if (name == null || origin == null || origin.region() == null || origin.vpcId() == null) {
            return Optional.empty();
        }
        String asked = name.toLowerCase(Locale.ROOT);
        int dot = asked.indexOf('.');
        if (dot < 0 || !asked.startsWith("i-")
                || !asked.substring(dot + 1).equals(AwsRegions.ec2PrivateDnsDomain(origin.region()))) {
            return Optional.empty();
        }
        return ec2.instanceInVpc(origin.accountId(), origin.region(), origin.vpcId(), asked.substring(0, dot))
                .map(instance -> answer(instance, type));
    }

    private static DnsAnswer answer(Instance instance, int type) {
        PrivateDnsNameOptions options = Ec2HostNames.of(instance);
        Stream<String> addresses = switch (type) {
            case A -> options.getEnableResourceNameDnsARecord() ? Stream.ofNullable(instance.getPrivateIpAddress())
                    : Stream.empty();
            case AAAA -> options.getEnableResourceNameDnsAAAARecord() ? ipv6Addresses(instance).limit(1)
                    : Stream.empty();
            default -> Stream.empty();
        };
        List<DnsRecord> records = addresses.map(address -> (DnsRecord) new DnsRecord.Address(type, address)).toList();
        return records.isEmpty() ? DnsAnswer.noData()
                : DnsAnswer.typedRecords(records, DnsAnswer.DEFAULT_TTL_SECONDS);
    }

    private static Stream<String> ipv6Addresses(Instance instance) {
        return instance.getNetworkInterfaces().stream().filter(eni -> eni.getDeviceIndex() == 0)
                .map(InstanceNetworkInterface::getIpv6Addresses).flatMap(List::stream);
    }
}
