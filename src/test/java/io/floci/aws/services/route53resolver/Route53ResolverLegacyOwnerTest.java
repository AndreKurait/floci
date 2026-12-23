package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.LegacyOwnerContract;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Records saved before stores kept accounts apart sit under bare keys. A domain list, endpoint or rule goes to the
 * account its ARN names, a DNSSEC configuration to the account recorded as its owner, and what names no account follows
 * its record: an endpoint's address requests, a rule's associations, and the tags kept under a resource's ARN. A record
 * that names no usable account is the default account's.
 */
class Route53ResolverLegacyOwnerTest extends LegacyOwnerContract {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String RULES = "route53resolver-rules.json";
    private static final String ASSOCIATIONS = "route53resolver-rule-associations.json";
    private static final String TAGS = "route53resolver-tags.json";
    private static final String RULE_ID = "rslvr-rr-1";
    private static final String ASSOCIATION_ID = "rslvr-rrassoc-1";
    private static final String VPC_ID = "vpc-1";

    private Route53ResolverService service;

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("route53resolver-domain-lists.json", "rslvr-fdl-1", "route53resolver",
                        "firewall-domain-list/rslvr-fdl-1", Route53ResolverLegacyOwnerTest::namingArn),
                Saved.byArn("route53resolver-endpoints.json", "rslvr-in-1", "route53resolver",
                        "resolver-endpoint/rslvr-in-1", Route53ResolverLegacyOwnerTest::namingArn),
                Saved.byArn(RULES, RULE_ID, "route53resolver", "resolver-rule/" + RULE_ID,
                        Route53ResolverLegacyOwnerTest::namingArn),
                Saved.byAccountId("route53resolver-dnssec-configs.json", REGION + "::" + VPC_ID,
                        Route53ResolverLegacyOwnerTest::namingOwner),
                Saved.byArnInKey(TAGS, "route53resolver", "resolver-rule/rslvr-rr-tagged", "", tagsOf("legacy")));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower("route53resolver-endpoint-ip-requests.json", "rslvr-in-1",
                MAPPER.createObjectNode().put("Region", REGION)));
    }

    @Override
    protected Set<String> ownerless() {
        return Set.of(ASSOCIATIONS);
    }

    @Override
    protected void start(StorageFactory stores) {
        service = new Route53ResolverService(stores, MAPPER, null);
    }

    @Test
    void aRuleAssociationGoesToTheAccountHoldingItsRule() {
        raw(ASSOCIATIONS).put(ASSOCIATION_ID, association(RULE_ID));
        raw(RULES).put(RULE_ID, namingArn(arn(OWNER, "resolver-rule/" + RULE_ID)));

        start();

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + ASSOCIATION_ID), raw(ASSOCIATIONS).keys()),
                () -> assertEquals(List.of(RULE_ID), service.resolverRuleIdsAssociatedWith(OWNER, VPC_ID)),
                () -> assertEquals(List.of(), service.resolverRuleIdsAssociatedWith(OTHER, VPC_ID)),
                () -> assertEquals(List.of(), service.resolverRuleIdsAssociatedWith(DEFAULT_ACCOUNT, VPC_ID)));
    }

    @Test
    void aRuleAssociationOfNoRuleSavedIsTheDefaultAccounts() {
        raw(ASSOCIATIONS).put(ASSOCIATION_ID, association("rslvr-rr-missing"));

        start();

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + ASSOCIATION_ID), raw(ASSOCIATIONS).keys()),
                () -> assertEquals(List.of("rslvr-rr-missing"),
                        service.resolverRuleIdsAssociatedWith(DEFAULT_ACCOUNT, VPC_ID)),
                () -> assertEquals(List.of(), service.resolverRuleIdsAssociatedWith(OWNER, VPC_ID)));
    }

    @Test
    void aRuleAssociationBroughtInAfterTheStartIsFoundByTheAccountHoldingItsRuleAlone() {
        raw(ASSOCIATIONS);
        start();
        raw(RULES).put(RULE_ID, namingArn(arn(OWNER, "resolver-rule/" + RULE_ID)));
        raw(ASSOCIATIONS).put(ASSOCIATION_ID, association(RULE_ID));

        Set<String> found = new TreeSet<>();
        for (String account : List.of(OTHER, DEFAULT_ACCOUNT, OWNER)) {
            as(account, () -> {
                try {
                    service.getResolverRuleAssociation(ASSOCIATION_ID, REGION);
                    found.add(account);
                } catch (AwsException expected) {
                    // The account does not hold the association.
                }
            });
        }
        assertEquals(Set.of(OWNER), found);
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheAssociationItsOwnStaysAndTheOldOneIsDroppedWithOneWarning() {
        raw(RULES).put(RULE_ID, namingArn(arn(OWNER, "resolver-rule/" + RULE_ID)));
        raw(ASSOCIATIONS).put(ASSOCIATION_ID, association(RULE_ID));
        ObjectNode own = association(RULE_ID);
        raw(ASSOCIATIONS).put(OWNER + "/" + ASSOCIATION_ID, own);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + ASSOCIATION_ID), raw(ASSOCIATIONS).keys()),
                () -> assertSame(own, raw(ASSOCIATIONS).get(OWNER + "/" + ASSOCIATION_ID).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void theOwnerOfALegacyRuleFindsItWithItsAssociationsAndTagsAfterTheStart() {
        String ruleArn = arn(OWNER, "resolver-rule/" + RULE_ID);
        raw(RULES).put(RULE_ID, namingArn(ruleArn));
        raw(ASSOCIATIONS).put(ASSOCIATION_ID, association(RULE_ID));
        raw(TAGS).put(ruleArn, tagsOf("legacy"));

        start();

        assertAll(
                () -> assertEquals(Optional.of(ruleArn), service.resolverRuleIn(OWNER, REGION, RULE_ID)
                        .map(rule -> rule.get("Arn").asString())),
                () -> assertEquals(Optional.empty(), service.resolverRuleIn(OTHER, REGION, RULE_ID)),
                () -> assertEquals(List.of(RULE_ID), service.resolverRuleIdsAssociatedWith(OWNER, VPC_ID)),
                () -> assertEquals(Map.of("env", "legacy"), service.storedTags(ruleArn, OWNER)),
                () -> assertEquals(Map.of(), service.storedTags(ruleArn, OTHER)));
    }

    private static String arn(String account, String resource) {
        return "arn:aws:route53resolver:" + REGION + ":" + account + ":" + resource;
    }

    private static ObjectNode namingArn(String arn) {
        return MAPPER.createObjectNode().put("Arn", arn);
    }

    private static ObjectNode namingOwner(String account) {
        return MAPPER.createObjectNode().put("OwnerId", account);
    }

    private static ObjectNode tagsOf(String value) {
        return MAPPER.createObjectNode().put("env", value);
    }

    private static ObjectNode association(String ruleId) {
        return MAPPER.createObjectNode().put("ResolverRuleId", ruleId).put("VPCId", VPC_ID);
    }
}
