package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.IpSet;
import io.floci.aws.services.wafv2.model.RegexPatternSet;
import io.floci.aws.services.wafv2.model.RuleGroup;
import io.floci.aws.services.wafv2.model.WafV2Resource;
import io.floci.aws.services.wafv2.model.WebAcl;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * WAF v2 resources saved before stores kept accounts apart. A logging configuration and a permission policy name their
 * owner in the key, the ARN of their web ACL or rule group, and an association in its web ACL.
 */
class WafV2LegacyOwnerTest extends LegacyOwnerContract {

    private static final String WEB_ACLS = "wafv2-webacls.json";
    private static final String KEY = REGION + "::REGIONAL:abc";

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn(WEB_ACLS, KEY, "wafv2", "regional/webacl/site/abc", arn -> resource(WebAcl.class, arn)),
                Saved.byArn("wafv2-ipsets.json", KEY, "wafv2", "regional/ipset/office/abc",
                        arn -> resource(IpSet.class, arn)),
                Saved.byArn("wafv2-regex-sets.json", KEY, "wafv2", "regional/regexpatternset/paths/abc",
                        arn -> resource(RegexPatternSet.class, arn)),
                Saved.byArn("wafv2-rule-groups.json", KEY, "wafv2", "regional/rulegroup/shared/abc",
                        arn -> resource(RuleGroup.class, arn)),
                Saved.byArn("wafv2-associations.json",
                        "arn:aws:elasticloadbalancing:" + REGION + ":" + OTHER + ":loadbalancer/app/web/1", "wafv2",
                        "regional/webacl/site/abc", arn -> arn == null ? "" : arn),
                Saved.byArnInKey("wafv2-logging.json", "wafv2", "regional/webacl/site/abc", "",
                        "{\"LogDestinationConfigs\":[]}"),
                Saved.byArnInKey("wafv2-policies.json", "wafv2", "regional/rulegroup/shared/abc", "",
                        "{\"Statement\":[]}"));
    }

    @Override
    protected void start(StorageFactory stores) {
        new WafV2Service(stores, regions, JacksonConfig.jsonMapper()).migrateLegacyKeys();
    }

    /** One saved before keys had a Region as well: it moves to its account, then onto the key of its Region. */
    @Test
    void aResourceKeyedByScopeAndIdGoesToTheAccountItsArnNamesUnderTheKeyOfItsRegion() {
        raw(WEB_ACLS).put("REGIONAL:abc", resource(WebAcl.class,
                "arn:aws:wafv2:eu-west-1:" + OWNER + ":regional/webacl/site/abc"));

        start();

        assertEquals(Set.of(OWNER + "/eu-west-1::REGIONAL:abc"), raw(WEB_ACLS).keys());
    }

    private static <T extends WafV2Resource> T resource(Class<T> type, String arn) {
        Map<String, String> fields = new HashMap<>(Map.of("id", "abc", "name", "site", "scope", "REGIONAL"));
        fields.put("arn", arn);
        return JacksonConfig.jsonMapper().convertValue(fields, type);
    }
}
