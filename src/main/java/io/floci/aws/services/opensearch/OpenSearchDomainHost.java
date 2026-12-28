package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.services.opensearch.model.Domain;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The host of a domain in AWS's form, {@code search-<name>-<id>.<region>.es.<dnsSuffix>}, or {@code vpc-<name>-<id>...}
 * for a domain in a VPC, with the DNS suffix of the Region's partition. The id is 26 characters, which Floci takes from
 * the domain's ARN, so a domain keeps its host across a restart, and two accounts' domains of one name have two. Such
 * an id begins with {@value #OWN_ID}, which no id of AWS does: those are in RFC 4648's alphabet, a to z and 2 to 7. A
 * domain can have one of AWS's form by {@code floci.services.opensearch.domain-ids}.
 *
 * @param id what tells the domains of one name apart
 */
record OpenSearchDomainHost(String domainName, String id, String region) {

    private static final int ID_LENGTH = 26;
    private static final int ID_BYTES = 15;
    private static final String OWN_ID = "00";
    private static final Pattern AWS_ID = Pattern.compile("[a-z2-7]{" + ID_LENGTH + "}");
    private static final Pattern FORM = Pattern.compile("(?:search|vpc)-([a-z][a-z0-9-]*)-([a-z0-9]{" + ID_LENGTH
            + "})\\.([a-z0-9-]+)\\.es\\.[a-z0-9.-]+(?::[0-9]+)?");

    /** The host Floci gives {@code domain}. */
    static String of(Domain domain) {
        String region = regionOf(domain);
        return (domain.getVpcOptions() != null ? "vpc-" : "search-") + domain.getDomainName() + "-" + idOf(domain) + "."
                + region + ".es." + AwsRegions.dnsSuffixFor(region);
    }

    /** Whether {@code id} has the form of an id AWS gives a domain. */
    static boolean isAwsId(String id) {
        return AWS_ID.matcher(id).matches();
    }

    /** What a request's host names, whatever its case and with or without a port; empty when it isn't a domain's. */
    static Optional<OpenSearchDomainHost> parse(String host) {
        Matcher form = FORM.matcher(host.toLowerCase(Locale.ROOT));
        return form.matches()
                ? Optional.of(new OpenSearchDomainHost(form.group(1), form.group(2), form.group(3))) : Optional.empty();
    }

    /** Whether {@code domain} has the name and is in the Region this host names. */
    boolean namesOneLike(Domain domain) {
        return domainName.equals(domain.getDomainName()) && region.equals(regionOf(domain));
    }

    /** Whether {@code domain} has this host's id. */
    boolean hasIdOf(Domain domain) {
        return id.equals(idOf(domain));
    }

    /** Whether the id is one Floci gave a domain, which may be deleted by now. */
    boolean hasOwnId() {
        return id.startsWith(OWN_ID);
    }

    // The digits of 15 bytes in base 32 are 24 at most, so two zeros or more stand before them.
    private static String idOf(Domain domain) {
        if (domain.getHostId() != null) {
            return domain.getHostId();
        }
        byte[] digest = Digests.sha256(domain.getArn().getBytes(StandardCharsets.UTF_8));
        String id = new BigInteger(1, digest, 0, ID_BYTES).toString(32);
        return "0".repeat(ID_LENGTH - id.length()) + id;
    }

    private static String regionOf(Domain domain) {
        return AwsArnUtils.parse(domain.getArn()).region();
    }
}
