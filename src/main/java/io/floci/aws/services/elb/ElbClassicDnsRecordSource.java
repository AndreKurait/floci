package io.floci.aws.services.elb;

import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsRecordSource;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Native Classic DNS names resolve to the owned listener before an HTTP authority is available. */
@ApplicationScoped
public class ElbClassicDnsRecordSource implements DnsRecordSource {
    private final ElbClassicService service;
    private final ElbClassicFrontendManager frontends;

    public ElbClassicDnsRecordSource(ElbClassicService service, ElbClassicFrontendManager frontends) {
        this.service = service;
        this.frontends = frontends;
    }

    @Override
    public Optional<DnsAnswer> resolveIpv4(String name) {
        return answer(name, false);
    }

    @Override
    public Optional<DnsAnswer> resolve(String name, int type, ClientVpc origin) {
        return answer(name, origin == null).map(answer -> type == 1 ? answer : DnsAnswer.noData());
    }

    private Optional<DnsAnswer> answer(String name, boolean outside) {
        if (!frontends.enabled()) {
            return Optional.empty();
        }
        List<ClassicLoadBalancer> matches = service.findByDnsName(name);
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        if (matches.size() != 1) {
            return Optional.of(DnsAnswer.refused());
        }
        List<String> addresses = frontends.addresses(matches.getFirst(), outside);
        return Optional.of(addresses.isEmpty() ? DnsAnswer.noData() : DnsAnswer.records(addresses, 60));
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type) {
        return resolve(name, type, null);
    }

    @Override
    public Optional<DnsAnswer> resolveAuthoritative(String name, int type, ClientVpc origin) {
        return resolve(name, type, origin);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type) {
        return resolveAliasTarget(name, hostedZoneId, type, (ClientVpc) null);
    }

    @Override
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, ClientVpc origin) {
        if (!frontends.enabled() || name == null || hostedZoneId == null) {
            return Optional.empty();
        }
        String target = name.toLowerCase(Locale.ROOT);
        if (target.startsWith("dualstack.")) {
            target = target.substring("dualstack.".length());
        }
        List<ClassicLoadBalancer> matches = service.findByDnsName(target);
        if (matches.isEmpty()) {
            return Optional.empty();
        }
        if (matches.size() != 1 || type != 1
                || !hostedZoneId.equals(matches.getFirst().getCanonicalHostedZoneNameId())) {
            return Optional.of(DnsAnswer.refused());
        }
        List<String> addresses = frontends.addresses(matches.getFirst(), origin == null);
        return Optional.of(addresses.isEmpty() ? DnsAnswer.noData() : DnsAnswer.records(addresses, 60));
    }
}
