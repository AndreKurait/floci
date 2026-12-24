package io.floci.aws.services.configservice;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.configservice.model.AccountAggregationSource;
import io.floci.aws.services.configservice.model.ConfigurationRecorder;
import io.floci.aws.services.configservice.model.RemediationConfiguration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What AWS Config gives the request-resources table of its own resources: the ARN a config rule, a configuration
 * recorder or a conformance pack of a name is stored under, the id Config minted for it included.
 */
class ConfigStoredResourceArnsTest {

    private static final String REGION = "us-east-1";

    private final AwsConfigService config = new AwsConfigService(new RegionResolver(REGION, "000000000000"), null);
    private final ConfigStoredResourceArns stored = new ConfigStoredResourceArns(config);

    @Test
    void aNameFindsTheArnItsResourceIsStoredUnderItsMintedIdIncluded() {
        ConfigFixtures.Stored arns = ConfigFixtures.stored(config, REGION);

        assertEquals(Optional.of(arns.rule()), stored.find("ConfigRule", List.of("versioning"), REGION));
        assertEquals(Optional.of(arns.recorder()), stored.find("ConfigurationRecorder", List.of("default"), REGION));
        assertEquals(Optional.of(arns.pack()), stored.find("ConformancePack", List.of("pack"), REGION));
    }

    @Test
    void aPutReachesTheRuleOfItsNameAndNoneForANewOne() {
        ConfigFixtures.Stored arns = ConfigFixtures.stored(config, REGION);

        assertEquals(List.of(arns.rule()), stored.through("ConfigRule.ConfigRuleName", "versioning", REGION));
        assertEquals(List.of(), stored.through("ConfigRule.ConfigRuleName", "new", REGION));
        assertEquals(List.of(), stored.through("ConfigRule.ConfigRuleName", "versioning", "eu-west-1"));
        assertEquals(List.of(), stored.through("ConformancePackName", "versioning", REGION));
    }

    @Test
    void aNameItHoldsNoneOfFindsNothing() {
        config.putConfigurationRecorder(REGION, new ConfigurationRecorder(null, "default", "role", null, null),
                List.of());
        assertEquals(Optional.empty(), stored.find("ConfigRule", List.of("missing"), REGION));
        assertEquals(Optional.empty(), stored.find("ConfigurationRecorder", List.of("other"), REGION));
        assertEquals(Optional.empty(), stored.find("ConformancePack", List.of("pack"), REGION));
        assertEquals(Optional.empty(), stored.find("ConfigurationRecorder", List.of("default"), "eu-west-1"));
        assertEquals(Optional.empty(), stored.find("AggregationAuthorization", List.of("default"), REGION));
    }

    /**
     * Tags reach an {@code aws:ResourceTag} condition only from a resource Config holds: a rule, a recorder or a
     * conformance pack. Tags {@code TagResource} stored on an ARN of another kind, with nothing behind it, satisfy
     * none, and neither does an ARN of a Region Config holds nothing in.
     */
    @Test
    void onlyAResourceConfigHoldsAnswersItsTags() {
        ConfigFixtures.Stored arns = ConfigFixtures.stored(config, REGION);
        config.tagResource(REGION, arns.rule(), List.of(Map.of("Key", "team", "Value", "blue")));
        String aggregator = "arn:aws:config:" + REGION + ":000000000000:organization-conformance-pack/q-x";
        config.tagResource(REGION, aggregator, List.of(Map.of("Key", "team", "Value", "blue")));

        assertEquals(Map.of("team", "blue"), stored.storedTags(arns.rule()));
        assertEquals(Map.of(), stored.storedTags(aggregator));
        assertEquals(Map.of(), stored.storedTags(arns.rule().replace(REGION, "zz-nowhere-9")));
    }

    /**
     * Reading the tags of a resource Config does not hold, in a Region it holds nothing in, creates no state for that
     * Region and no lock: an ARN a request names, denied ones included, leaves nothing behind.
     */
    @Test
    void readingAResourceItDoesNotHoldLeavesNoStateBehind() {
        ConfigFixtures.stored(config, REGION);
        String before = config.heldState();
        for (String kind : List.of("config-rule/config-rule-x", "conformance-pack/pack/conformance-pack-x",
                "aggregation-authorization/111122223333/eu-west-1", "configuration-recorder/default/x")) {
            assertEquals(Map.of(), stored.storedTags("arn:aws:config:zz-nowhere-9:000000000000:" + kind));
            assertEquals(Map.of(), stored.storedTags("arn:aws:config:" + REGION + ":000000000000:" + kind));
        }

        assertEquals(before, config.heldState());
    }

    /** A configuration aggregator is found by name under its minted ARN, and its tags answer an aws:ResourceTag. */
    @Test
    void aConfigurationAggregatorFindsItsArnAndItsTags() {
        String arn = config.putConfigurationAggregator(REGION, "agg",
                List.of(new AccountAggregationSource(List.of("111122223333"), true, null)), null,
                List.of(Map.of("Key", "team", "Value", "blue")), null).configurationAggregatorArn();

        assertEquals(Optional.of(arn), stored.find("ConfigurationAggregator", List.of("agg"), REGION));
        assertEquals(Optional.empty(), stored.find("ConfigurationAggregator", List.of("other"), REGION));
        assertEquals(Map.of("team", "blue"), stored.storedTags(arn));
        assertEquals(Map.of(), stored.storedTags(arn.replace(REGION, "zz-nowhere-9")));
    }

    /** A remediation configuration is found by the name of its rule, and by no rule's that has none. */
    @Test
    void aRemediationConfigurationIsFoundByItsRulesName() {
        ConfigFixtures.stored(config, REGION);
        assertEquals(Optional.empty(), stored.find("RemediationConfiguration", List.of("versioning"), REGION));
        config.putRemediationConfigurations(REGION, List.of(new RemediationConfiguration("versioning", "SSM_DOCUMENT",
                "AWS-ConfigureS3BucketVersioning", null, null, null, null, null, null, null, null)));
        String arn = config.describeRemediationConfigurations(REGION, List.of("versioning")).getFirst().arn();

        assertEquals(Optional.of(arn), stored.find("RemediationConfiguration", List.of("versioning"), REGION));
        assertEquals(Optional.empty(), stored.find("RemediationConfiguration", List.of("versioning"), "eu-west-1"));
    }

    /** An organization config rule is found by name under its minted ARN, and its tags answer an aws:ResourceTag. */
    @Test
    void anOrganizationConfigRuleFindsItsArnAndItsTags() {
        ObjectNode metadata = new ObjectMapper().createObjectNode().put("RuleIdentifier", "X");
        String arn = config.putOrganizationConfigRule(REGION, "org", metadata, null, null, null,
                List.of(Map.of("Key", "team", "Value", "blue"))).organizationConfigRuleArn();

        assertEquals(Optional.of(arn), stored.find("OrganizationConfigRule", List.of("org"), REGION));
        assertEquals(Optional.empty(), stored.find("OrganizationConfigRule", List.of("other"), REGION));
        assertEquals(Map.of("team", "blue"), stored.storedTags(arn));
        assertEquals(Map.of(), stored.storedTags(arn.replace(REGION, "zz-nowhere-9")));
    }
}
