package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsRecordSource;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Optional;

/** Resolves an API Gateway alias only from its existing native domain. */
@ApplicationScoped
public class ApiGatewayDnsRecordSource implements DnsRecordSource {
    private final ApiGatewayService service;
    private final EmbeddedDnsServer dns;

    public ApiGatewayDnsRecordSource(ApiGatewayService service, EmbeddedDnsServer dns) {
        this.service = service;
        this.dns = dns;
    }

    @Override
    public Optional<DnsAnswer> resolveIpv4(String name) {
        return Optional.empty();
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type) {
        return resolveAliasTargetInVpc(name, hostedZoneId, type, null);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, ClientVpc origin) {
        return resolveAliasTarget(name, hostedZoneId, type, null, origin);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, String listenerAddress) {
        return resolveAliasTarget(name, hostedZoneId, type, listenerAddress, null);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type,
                                                 String listenerAddress, ClientVpc origin) {
        if (name == null) {
            return Optional.empty();
        }
        String host = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        Optional<ApiGatewayService.DomainDnsTarget> target;
        try {
            target = service.findDomainDnsTarget(host);
        } catch (AwsException expected) {
            // An ambiguous native target is refused rather than selecting another account's domain.
            if (!"ConflictException".equals(expected.getErrorCode())) {
                throw expected;
            }
            return Optional.of(DnsAnswer.refused());
        }
        return target.map(domain -> {
            if ((type != 1 && type != 28) || !domain.hostedZoneId().equals(hostedZoneId)) {
                return DnsAnswer.refused();
            }
            if (type == 28) {
                return DnsAnswer.noData();
            }
            return (listenerAddress == null ? dns.publicApiAddress(origin)
                    : dns.publicApiAddress(listenerAddress, origin))
                    .map(address -> DnsAnswer.records(List.of(address), 60))
                    .orElseGet(DnsAnswer::noData);
        });
    }
}
