package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.services.route53.Route53ZoneFeatures.Guardrail;
import io.floci.aws.services.route53.model.CidrRoutingConfig;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.HostedZoneFeatures;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Stops a change to the records of a hosted zone that would take part of the domain offline. Each guardrail judges the
 * zone "as it would be after the whole request"
 * (https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/hosted-zones-change-guardrails.html).
 */
final class Route53ChangeGuardrails {

    private static final String NS = "NS";
    /** What a value has in it that "looks like one of its own name servers". */
    private static final String ROUTE_53_NAME_SERVER = "awsdns";
    private static final Pattern NAME_SERVER_FORMAT = Pattern.compile(
            "ns-\\d+\\.awsdns-\\d+\\.(com|net|org|co\\.uk)\\.?|ns(-intl)?-\\d+\\.awsdns-cn-\\d+\\.[a-z]+\\.?");

    /** A public hosted zone and the name servers it was given. */
    record ServedZone(String id, List<String> nameServers) {

        boolean isServedBy(String nameServer) {
            String asked = Route53Service.normalizeRecordName(nameServer);
            return nameServers.stream().map(Route53Service::normalizeRecordName).anyMatch(asked::equals);
        }
    }

    private final Route53QueryActivity activity;
    private final Function<String, List<ServedZone>> publicZonesNamed;

    /** @param publicZonesNamed the public hosted zones of a name, of every account */
    Route53ChangeGuardrails(Route53QueryActivity activity, Function<String, List<ServedZone>> publicZonesNamed) {
        this.activity = activity;
        this.publicZonesNamed = publicZonesNamed;
    }

    /** @param written the records the request creates or changes */
    void check(HostedZone zone, List<ResourceRecordSet> before, List<ResourceRecordSet> after,
               List<ResourceRecordSet> written) {
        HostedZoneFeatures features = Route53Service.featuresOf(zone);
        List<ResourceRecordSet> kept = written.stream()
                .filter(record -> after.stream().anyMatch(left -> Route53Service.sameRecord(left, record))).toList();
        for (Guardrail guardrail : Guardrail.values()) {
            if (!guardrail.isOnFor(features, zone.isPrivateZone())) {
                continue;
            }
            switch (guardrail) {
                case NS_FORMAT_CHECK -> checkFormat(kept);
                case NS_DELEGATION_AUTHORITY_CHECK -> checkAuthority(zone, kept);
                case NS_OCCLUSION_CHECK -> checkOcclusion(zone, before, after, kept);
                case ALIAS_TARGET_CHECK -> checkAliasTargets(zone, before, after);
                case ACTIVE_RECORD_CHECK -> checkActiveRecords(zone, before, after);
                case ACTIVE_DELEGATION_CHECK -> checkActiveDelegations(zone, before, after);
            }
        }
    }

    private static void checkFormat(List<ResourceRecordSet> written) {
        for (ResourceRecordSet record : written) {
            values(record).filter(value -> NS.equals(record.getType()) && isRoute53NameServer(value)
                            && !NAME_SERVER_FORMAT.matcher(value.toLowerCase(Locale.ROOT)).matches())
                    .findFirst().ifPresent(value -> {
                        throw rejected(Guardrail.NS_FORMAT_CHECK, record, "The value '" + value
                                + "' looks like a Route 53 name server but isn't one. Correct the name server.");
                    });
        }
    }

    private void checkAuthority(HostedZone zone, List<ResourceRecordSet> written) {
        for (ResourceRecordSet record : written) {
            if (!isDelegation(zone, record)) {
                continue;
            }
            List<ServedZone> served = publicZonesNamed.apply(record.getName());
            values(record).filter(value -> isRoute53NameServer(value)
                            && served.stream().noneMatch(child -> child.isServedBy(value)))
                    .findFirst().ifPresent(value -> {
                        throw rejected(Guardrail.NS_DELEGATION_AUTHORITY_CHECK, record, "The name server '" + value
                                + "' doesn't serve a public hosted zone for the subdomain. Create the hosted zone "
                                + "first, and use the name servers that Route 53 assigns to it.");
                    });
        }
    }

    /** "The guardrail rejects whichever record you add second", so a record that was there before is left alone. */
    private static void checkOcclusion(HostedZone zone, List<ResourceRecordSet> before, List<ResourceRecordSet> after,
                                       List<ResourceRecordSet> written) {
        for (ResourceRecordSet added : written) {
            if (before.stream().anyMatch(record -> sameNameAndType(record, added))) {
                continue;
            }
            for (ResourceRecordSet other : after) {
                if (isDelegation(zone, other) && isOccluded(added, other)) {
                    throw rejected(Guardrail.NS_OCCLUSION_CHECK, added, "The hosted zone delegates "
                            + other.getName() + " to other name servers, which hides the record. Create the record "
                            + "in the hosted zone of the subdomain, or delete the delegation.");
                }
                if (isDelegation(zone, added) && isOccluded(other, added)) {
                    throw rejected(Guardrail.NS_OCCLUSION_CHECK, added, "The delegation would hide the record "
                            + name(other) + ". Delete the records at or under the subdomain first.");
                }
            }
        }
    }

    /**
     * Whether {@code delegation} hides {@code record}: not itself, a DS record at its name or the address of one of its
     * name servers.
     */
    private static boolean isOccluded(ResourceRecordSet record, ResourceRecordSet delegation) {
        String recordName = Route53Service.normalizeRecordName(record.getName());
        String delegated = Route53Service.normalizeRecordName(delegation.getName());
        if (!DomainNames.isWithin(recordName, delegated)) {
            return false;
        }
        if (recordName.equals(delegated) && (NS.equals(record.getType()) || "DS".equals(record.getType()))) {
            return false;
        }
        boolean address = "A".equals(record.getType()) || "AAAA".equals(record.getType());
        return !address || values(delegation).map(Route53Service::normalizeRecordName).noneMatch(recordName::equals);
    }

    private static void checkAliasTargets(HostedZone zone, List<ResourceRecordSet> before,
                                          List<ResourceRecordSet> after) {
        for (ResourceRecordSet gone : before) {
            if (after.stream().anyMatch(record -> sameNameAndType(record, gone))) {
                continue;
            }
            after.stream().filter(record -> isAliasOf(zone, record, gone)).findFirst().ifPresent(alias -> {
                throw rejected(Guardrail.ALIAS_TARGET_CHECK, gone, "The alias record " + name(alias)
                        + " points to it. Delete or retarget the alias record first or in the same request.");
            });
        }
    }

    private static boolean isAliasOf(HostedZone zone, ResourceRecordSet record, ResourceRecordSet target) {
        return record.getAliasTarget() != null && record.getAliasTarget().getDnsName() != null
                && record.getType().equals(target.getType())
                && zone.getId().equals(Route53Service.hostedZoneId(record.getAliasTarget()))
                && Route53Service.normalizeRecordName(record.getAliasTarget().getDnsName())
                .equals(Route53Service.normalizeRecordName(target.getName()));
    }

    private void checkActiveRecords(HostedZone zone, List<ResourceRecordSet> before, List<ResourceRecordSet> after) {
        for (ResourceRecordSet gone : before) {
            if (NS.equals(gone.getType()) || after.stream().anyMatch(record -> Route53Service.sameRecord(record, gone))
                    || after.stream().anyMatch(record -> sameNameAndType(record, gone) && answersFor(record, gone))) {
                continue;
            }
            if (activity.isRecordInUse(zone.getId(), gone.getName(), gone.getType(), gone.getTtl())) {
                throw rejected(Guardrail.ACTIVE_RECORD_CHECK, gone, "It answered a DNS query recently, and no other "
                        + "record would answer its clients. Wait until it is no longer in use.");
            }
        }
    }

    /**
     * Whether {@code remaining} still answers the clients of {@code gone}, of the same name and type: any record does,
     * but of an IP-based set only "the remaining default record of the same CIDR collection", and of an AZ-affinity set
     * only "a remaining record for a larger area". Geolocation sets are not told apart, as Floci's DNS answers no query
     * from them and they are never in use.
     */
    private static boolean answersFor(ResourceRecordSet remaining, ResourceRecordSet gone) {
        if (gone.getAzAffinity() != null && remaining.getAzAffinity() != null) {
            return Route53AzAffinityRouting.covers(remaining, gone);
        }
        CidrRoutingConfig routing = gone.getCidrRoutingConfig();
        CidrRoutingConfig left = remaining.getCidrRoutingConfig();
        return routing == null || left != null && CidrRoutingConfig.DEFAULT_LOCATION.equals(left.locationName())
                && routing.collectionId().equals(left.collectionId());
    }

    private void checkActiveDelegations(HostedZone zone, List<ResourceRecordSet> before,
                                        List<ResourceRecordSet> after) {
        for (ResourceRecordSet gone : before) {
            if (!isDelegation(zone, gone) || after.stream().anyMatch(record -> sameNameAndType(record, gone))) {
                continue;
            }
            boolean referred = activity.isRecordInUse(zone.getId(), gone.getName(), NS, gone.getTtl());
            boolean served = !zone.isPrivateZone() && publicZonesNamed.apply(gone.getName()).stream()
                    .anyMatch(child -> values(gone).anyMatch(child::isServedBy)
                            && activity.isZoneInUse(child.id(), gone.getTtl()));
            if (referred || served) {
                throw rejected(Guardrail.ACTIVE_DELEGATION_CHECK, gone, "Resolvers still use the delegation. Wait "
                        + "until it is no longer in use.");
            }
        }
    }

    private static boolean isDelegation(HostedZone zone, ResourceRecordSet record) {
        return NS.equals(record.getType()) && !Route53Service.normalizeRecordName(record.getName())
                .equals(Route53Service.normalizeRecordName(zone.getName()));
    }

    private static boolean isRoute53NameServer(String value) {
        return value.toLowerCase(Locale.ROOT).contains(ROUTE_53_NAME_SERVER);
    }

    private static boolean sameNameAndType(ResourceRecordSet one, ResourceRecordSet other) {
        return one.getType().equals(other.getType()) && Route53Service.normalizeRecordName(one.getName())
                .equals(Route53Service.normalizeRecordName(other.getName()));
    }

    private static Stream<String> values(ResourceRecordSet record) {
        return record.getRecords() == null ? Stream.empty() : record.getRecords().stream()
                .map(ResourceRecord::getValue).filter(value -> value != null && !value.isBlank()).map(String::strip);
    }

    private static String name(ResourceRecordSet record) {
        return "[name='" + record.getName() + "', type='" + record.getType() + "'"
                + (record.getSetIdentifier() == null ? "" : ", set-identifier='" + record.getSetIdentifier() + "'")
                + "]";
    }

    private static AwsException rejected(Guardrail guardrail, ResourceRecordSet record, String reason) {
        return new AwsException("InvalidChangeBatch", "The Change Guardrail " + guardrail + " rejected the change to "
                + "the resource record set " + name(record) + ": " + reason, 400);
    }
}
