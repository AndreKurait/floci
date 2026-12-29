package io.floci.aws.services.organizations;

import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * What IAM asks Organizations of the resources a request names: the account, OU, root, policy or handshake a request
 * names by its id alone, the one variable of its ARN the request-resources table fills, whose ARN also carries the id
 * of its organization ({@code account/o-<organization>/<account>}), found as the caller's handler finds it, in the
 * caller's organization or, for a handshake, where the caller sent or receives it; and the tags it keeps on an
 * account, root, OU, policy or resource policy, which the table's resource-tag keys for the type take as their values
 * ({@code aws:ResourceTag/<key>}). Organizations' ARNs carry no Region, so the Region a request gives finds nothing
 * else.
 */
@ApplicationScoped
public class OrganizationsStoredResourceArns implements StoredResourceArns {

    private static final String DESCRIBE_HANDSHAKE = "organizations:DescribeHandshake";
    private static final String DESCRIBE_EFFECTIVE_POLICY = "organizations:DescribeEffectivePolicy";
    private static final String OPEN_ORGANIZATION = "/o-*/";
    private static final String POLICY_TYPE = "Type";
    private static final Pattern READ = Pattern.compile("organizations:(?:Describe|List)");

    private final OrganizationsService organizations;
    private final RegionResolver regionResolver;

    @Inject
    public OrganizationsStoredResourceArns(OrganizationsService organizations, RegionResolver regionResolver) {
        this.organizations = organizations;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "organizations";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1) {
            return Optional.empty();
        }
        String caller = regionResolver.getAccountId();
        String id = names.getFirst();
        if ("organizationalunit".equals(type)) {
            return organizations.findOrganizationalUnitArn(caller, id);
        }
        return switch (ArnResourcePrefix.forStem(
                OrganizationsResourceType.values(), Objects.requireNonNull(type))) {
            case ACCOUNT -> organizations.findAccountArn(caller, id);
            case ROOT -> organizations.findRootArn(caller, id);
            case POLICY -> organizations.findPolicyArn(caller, id);
            case HANDSHAKE -> organizations.findHandshakeArn(caller, id);
            case null, default -> Optional.empty();
        };
    }

    /** What a {@code TargetId}, {@code ParentId}, {@code ChildId} or {@code ResourceId} is the id of. */
    @Override
    public List<String> through(String member, String value, String region) {
        return organizations.findResourceArn(regionResolver.getAccountId(), value).stream().toList();
    }

    /**
     * The ARN with the id of the caller's organization in it, which a request never gives: what a create makes is in
     * that organization, as a policy of its management account names it ({@code ou/o-<organization>/*}).
     */
    @Override
    public Optional<String> spelled(String arn) {
        return arn.contains(OPEN_ORGANIZATION)
                ? organizations.findOrganizationId(regionResolver.getAccountId())
                        .map(id -> arn.replace(OPEN_ORGANIZATION, "/" + id + "/"))
                : Optional.empty();
    }

    /** The {@code Type} of a policy, as DescribePolicy gives it. */
    @Override
    public Optional<String> recorded(String arn, String member) {
        return POLICY_TYPE.equals(member)
                ? organizations.findPolicyType(regionResolver.getAccountId(), arn) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(organizations.storedTags(regionResolver.getAccountId(), arn));
    }

    /**
     * A handshake the caller receives, which its organization's management account holds: the recipient acts on it in
     * that account. Any other resource of the organization a member names is one Organizations acts on as the
     * organization's.
     */
    @Override
    public boolean reachedInItsAccount(String arn, String accountId) {
        return organizations.handshakeSentTo(arn, accountId);
    }

    /**
     * What a member account reads of its organization on its own policies alone, the root of the account allowed and an
     * IAM identity by what it grants. The organization's resource policy is another account's there: its Allow grants
     * the identity nothing and a Deny in it still refuses.
     *
     * <ul>
     * <li>The handshake inviting it: a party to it, as DescribeHandshake lets the invitee read it beside the
     *     management account that sent it.</li>
     * <li>Its own effective policy: "You can call this operation from any account in a organization"
     *     (DescribeEffectivePolicy, AWS Organizations API Reference).</li>
     * <li>All of the organization for a delegated administrator, which "also has these read-only permissions" (AWS
     *     Organizations User Guide, "Delegated administrator for AWS services that work with Organizations"): the
     *     Describe and List actions among those a delegation policy may give, which is the list the page has.</li>
     * </ul>
     *
     * <p>Any other request of a member, or of an account that is no party to the handshake, is judged across accounts,
     * the organization's resource policy deciding beside its own.
     */
    @Override
    public boolean ownedByCaller(String action, String arn, String accountId) {
        return DESCRIBE_HANDSHAKE.equals(action) && organizations.handshakeAddressedTo(arn, accountId)
                || DESCRIBE_EFFECTIVE_POLICY.equals(action) && organizations.isMemberAccount(arn, accountId)
                || READ.matcher(action).lookingAt() && !ResourcePolicyRequirements.givenByNoPolicy(action, arn)
                        && organizations.administersOrganizationOf(arn, accountId);
    }
}
