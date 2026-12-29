package io.floci.aws.services.securityhub;

import io.floci.aws.services.securityhub.FindingFilters.Use;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.securityhub.SecurityHubFixtures.json;
import static java.util.stream.Collectors.joining;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FindingFiltersTest {

    private static final Instant NOW = Instant.parse("2026-12-15T10:00:00Z");
    private static final JsonNode FINDING = json("""
            {'Id':'one','Title':'GuardDuty Lambda','Types':['TTPs/Discovery','Effects'],'Confidence':80,
             'CreatedAt':'2026-12-10T10:00:00Z','UpdatedAt':'2026-12-15T09:00:00+00:00',
             'Severity':{'Label':'HIGH','Normalized':70,'Product':8.5},
             'Compliance':{'SecurityControlParameters':[{'Name':'days','Value':['90']}],
                           'AssociatedStandards':[{'StandardsId':'standards/cis'}]},
             'Network':{'SourceIpV4':'10.0.1.7','SourceIpV6':'2001:db8::1','DestinationPort':443},
             'FirstObservedAt':'2026-12-10T11:00:00+0100','LastObservedAt':'2026-12-20T10:00:00Z',
             'Process':{'Name':'sh'},
             'Malware':[{'Name':'worm'}],'ThreatIntelIndicators':[{'Type':'DOMAIN','Category':'BACKDOOR'}],
             'Remediation':{'Recommendation':{'Text':'patch'}},'Note':{'Text':'seen'},
             'RelatedFindings':[{'Id':'two'}],'Vulnerabilities':[{'FixAvailable':'YES'}],
             'FindingProviderFields':{'Severity':{'Label':'LOW','Original':'8'},'Types':['TTPs'],
                                      'RelatedFindings':[{'Id':'three'}]},
             'UserDefinedFields':{'team':'red'},'Workflow':{'Status':'NEW'},'WorkflowState':'ASSIGNED',
             'Resources':[{'Type':'AwsEc2Instance','Id':'i-1','Region':'us-east-1','Tags':{'env':'prod'},
                           'Details':{'AwsEc2Instance':{'VpcId':'vpc-1','IpV4Addresses':['192.0.2.1']}}},
                          {'Type':'Container','Id':'c-1','ApplicationName':'shop','Owner':{'Account':{'Id':'42'}},
                           'Details':{'Container':{'ImageName':'nginx'},'Other':{'tier':'web'}}},
                          {'Type':'AwsS3Bucket','Id':'b-1','Details':{'AwsS3Bucket':{'OwnerName':'ada'}}}]}""");

    @ParameterizedTest
    @CsvSource({"Id, one", "Type, Effects", "SeverityLabel, HIGH", "ComplianceSecurityControlParametersName, days",
        "ComplianceSecurityControlParametersValue, 90", "ComplianceAssociatedStandardsId, standards/cis",
        "ProcessName, sh", "MalwareName, worm", "ThreatIntelIndicatorType, DOMAIN", "RecommendationText, patch",
        "NoteText, seen", "RelatedFindingsId, two", "VulnerabilitiesFixAvailable, YES", "WorkflowStatus, NEW",
        "FindingProviderFieldsSeverityOriginal, 8", "FindingProviderFieldsTypes, TTPs", "ResourceType, Container",
        "ResourceId, i-1", "ResourceRegion, us-east-1", "ResourceAwsEc2InstanceVpcId, vpc-1",
        "ResourceContainerImageName, nginx", "ResourceApplicationName, shop", "ResourceOwnerAccountId, 42",
        "WorkflowState, ASSIGNED", "ThreatIntelIndicatorCategory, BACKDOOR", "ResourceAwsS3BucketOwnerName, ada",
        "FindingProviderFieldsSeverityLabel, LOW", "FindingProviderFieldsRelatedFindingsId, three"})
    void anAttributeIsReadWhereTheFindingHoldsIt(String attribute, String value) {
        assertTrue(matches("{'" + attribute + "':[{'Value':'" + value + "','Comparison':'EQUALS'}]}"));
        assertFalse(matches("{'" + attribute + "':[{'Value':'" + value + "','Comparison':'NOT_EQUALS'}]}"));
        assertFalse(matches("{'" + attribute + "':[{'Value':'other'}]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{'Title':[{'Value':'Lambda','Comparison':'CONTAINS'},{'Value':'none','Comparison':'CONTAINS'}]}",
        "{'Title':[{'Value':'EC2','Comparison':'NOT_CONTAINS'}]}",
        "{'Title':[{'Value':'Guard','Comparison':'PREFIX'},{'Value':'Guard','Comparison':'NOT_EQUALS'}]}",
        "{'Title':[{'Value':'Mac','Comparison':'PREFIX_NOT_EQUALS'}]}",
        "{'ResourceTags':[{'Key':'env','Value':'prod','Comparison':'EQUALS'}]}",
        "{'ResourceTags':[{'Key':'owner','Value':'prod','Comparison':'NOT_EQUALS'}]}",
        "{'UserDefinedFields':[{'Key':'team','Value':'re','Comparison':'CONTAINS'}]}",
        "{'ResourceDetailsOther':[{'Key':'tier','Value':'web','Comparison':'EQUALS'}]}",
        "{'Confidence':[{'Gte':80,'Lt':90}]}", "{'Confidence':[{'Eq':1},{'Eq':80}]}",
        "{'CreatedAt':[{'Start':'2026-12-10T10:00:00Z','End':'2026-12-10T10:00:00Z'}]}",
        "{'FirstObservedAt':[{'Start':'2026-12-10T10:00:00.000Z','End':'2026-12-10T11:00:00+01:00'}]}",
        "{'CreatedAt':[{'DateRange':{'Value':7,'Unit':'DAYS'}}]}",
        "{'CreatedAt':[{'DateRange':{'Value':3,'Unit':'DAYS','Comparison':'OLDER_THAN'}}]}",
        "{'UpdatedAt':[{'DateRange':{'Value':1,'Unit':'DAYS','Comparison':'WITHIN'}}]}",
        // Nothing says that AWS refuses a range without its unit or a condition without a bound.
        "{'CreatedAt':[{'DateRange':{'Value':7}}]}", "{'CreatedAt':[{}]}", "{'Confidence':[{}]}"})
    void aRulesCriteriaMatch(String criteria) {
        assertTrue(FindingFilters.of(json(criteria), Use.AUTOMATION_RULE).matches(FINDING, NOW), criteria);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{'Title':[{'Value':'Lambda','Comparison':'NOT_CONTAINS'}]}",
        "{'Title':[{'Value':'Guard','Comparison':'PREFIX'},{'Value':'GuardDuty Lambda','Comparison':'NOT_EQUALS'}]}",
        "{'Title':[{'Value':'GuardDuty Lambda'}],'Id':[{'Value':'two'}]}",
        "{'Description':[{'Value':'x','Comparison':'NOT_EQUALS'}]}",
        "{'ResourceTags':[{'Key':'env','Value':'prod','Comparison':'NOT_EQUALS'}]}",
        "{'ResourceTags':[{'Key':'owner','Value':'prod','Comparison':'EQUALS'}]}",
        "{'Confidence':[{'Gt':80}]}", "{'Criticality':[{'Gte':0}]}",
        "{'Title':[{'Value':'guard','Comparison':'PREFIX'}]}",
        "{'Title':[{'Value':'Guard','Comparison':'PREFIX_NOT_EQUALS'}]}",
        "{'CreatedAt':[{'DateRange':{'Value':3,'Unit':'DAYS'}}]}", "{'CreatedAt':[{'DateRange':{'Value':3}}]}",
        "{'CreatedAt':[{'DateRange':{'Value':7,'Unit':'DAYS','Comparison':'OLDER_THAN'}}]}",
        "{'NoteUpdatedAt':[{}]}", "{'Criticality':[{}]}",
        "{'LastObservedAt':[{'DateRange':{'Value':7,'Unit':'DAYS'}}]}",
        "{'CreatedAt':[{'End':'2026-12-09T00:00:00Z'}]}", "{'NoteUpdatedAt':[{'End':'2026-12-09T00:00:00Z'}]}"})
    void aRulesCriteriaDoNotMatch(String criteria) {
        assertFalse(FindingFilters.of(json(criteria), Use.AUTOMATION_RULE).matches(FINDING, NOW), criteria);
    }

    @Test
    void addressesNumbersAndSamplesAreCompared() {
        assertTrue(matches("{'NetworkSourceIpV4':[{'Cidr':'10.0.0.0/16'}],'NetworkDestinationPort':[{'Eq':443}]}"));
        assertFalse(matches("{'NetworkSourceIpV4':[{'Cidr':'10.1.0.0/16'}]}"));
        assertFalse(matches("{'NetworkSourceIpV4':[{'Cidr':'::/0'}]}"));
        assertTrue(matches("{'NetworkSourceIpV6':[{'Cidr':'2001:db8::/32'}]}"));
        assertTrue(matches("{'ResourceAwsEc2InstanceIpV4Addresses':[{'Cidr':'192.0.2.0/24'}]}"));
        assertTrue(matches("{'Sample':[{'Value':false}],'SeverityProduct':[{'Gte':8.5}]}"));
        assertFalse(matches("{'Sample':[{'Value':true}]}"));
    }

    @Test
    void aKeywordIsFoundAnywhereInTheFinding() {
        assertTrue(matches("{'Keyword':[{'Value':'none'},{'Value':'LAMBDA'}]}"));
        assertTrue(matches("{'Keyword':[{'Value':'nginx'}]}"));
        assertFalse(matches("{'Keyword':[{'Value':'cloudfront'}]}"));
    }

    @Test
    void findingsAreOrderedByAnAttribute() {
        JsonNode critical = json("{'Id':'a','Severity':{'Label':'CRITICAL'},'Confidence':9}");
        JsonNode low = json("{'Id':'b','Severity':{'Label':'LOW'},'Confidence':10}");
        JsonNode none = json("{'Id':'c'}");
        assertEquals("cba", ordered("Id", "desc", low, none, critical));
        assertEquals("bac", ordered("SeverityLabel", "asc", none, critical, low));
        assertEquals("bac", ordered("Confidence", "desc", none, critical, low));
    }

    private static String ordered(String attribute, String order, JsonNode... findings) {
        return Stream.of(findings).sorted(FindingFilters.order(json("[{'Field':'" + attribute + "','SortOrder':'"
                + order + "'}]"))).map(finding -> finding.path("Id").asString()).collect(joining());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'Nothing':[{'Value':'a'}]}", "{'Keyword':[{}]}", "{'Title':[]}",
        "{'Title':[{'Comparison':'EQUALS'}]}", "{'Title':[{'Value':'a','Comparison':'CONTAINS_WORD'}]}",
        "{'Title':[{'Value':'a','Comparison':'CONTAINS'}]}", "{'Title':[{'Value':'a'},{'Value':'b',"
        + "'Comparison':'PREFIX_NOT_EQUALS'}]}", "{'ResourceTags':[{'Value':'a','Comparison':'EQUALS'}]}",
        "{'CreatedAt':[{'Start':'yesterday'}]}", "{'NetworkSourceIpV4':[{'Cidr':'ten'}]}",
        "{'NetworkSourceIpV4':[{'Cidr':'10.0.0.1'}]}"})
    void conditionsThatAreNotValidAreRefused(String filters) {
        assertRefused(filters, Use.INSIGHT);
        assertRefused(filters, Use.GET_FINDINGS);
    }

    @Test
    void aRuleTakesContainsButNotEveryAttributeNorAnyNumberOfValues() {
        assertRefused("{'NetworkProtocol':[{'Value':'TCP'}]}", Use.AUTOMATION_RULE);
        assertRefused("{'Title':[{'Value':'a','Comparison':'CONTAINS'},{'Value':'b','Comparison':'PREFIX'}]}",
                Use.AUTOMATION_RULE);
        FindingFilters.of(json("{'Title':[" + values(100) + "]}"), Use.AUTOMATION_RULE);
        assertRefused("{'Title':[" + values(101) + "]}", Use.AUTOMATION_RULE);
        assertRefused("{'NoteText':[" + values(21) + "]}", Use.AUTOMATION_RULE);
        assertRefused("{'NoteText':[" + values(21) + "]}", Use.GET_FINDINGS);
    }

    @Test
    void findingsAreGroupedByTheValuesOfAnyAttribute() {
        assertEquals(Set.of("i-1", "c-1", "b-1"), FindingFilters.values(FINDING, "ResourceId"));
        assertEquals(Set.of("70"), FindingFilters.values(FINDING, "SeverityNormalized"));
        assertEquals(Set.of(), FindingFilters.values(FINDING, "ProductName"));
        assertTrue(FindingFilters.groups("ResourceId"));
        assertEquals(Set.of("2026-12-10T10:00:00Z"), FindingFilters.values(FINDING, "CreatedAt"));
        assertEquals(Set.of(), FindingFilters.values(FINDING, "ResourceTags"));
        assertTrue(FindingFilters.groups("CreatedAt"));
        assertTrue(FindingFilters.groups("ResourceTags"));
        assertFalse(FindingFilters.groups("Nothing"));
    }

    private static String values(int count) {
        return IntStream.range(0, count).mapToObj(number -> "{'Value':'" + number + "'}").collect(joining(","));
    }

    private static boolean matches(String filters) {
        return FindingFilters.of(json(filters), Use.INSIGHT).matches(FINDING, NOW);
    }

    private static void assertRefused(String filters, Use use) {
        JsonNode read = json(filters);
        SecurityHubFixtures.assertRefused("InvalidInputException", () -> FindingFilters.of(read, use));
    }
}
