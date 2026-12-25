package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The filters of findings, as the API Reference's StringFilter, MapFilter, NumberFilter, DateFilter and IpFilter say. */
class SecurityHubFindingFiltersTest {

    private static final Instant NOW = Instant.parse("2026-01-10T00:00:00Z");
    private static final JsonNode FINDING = json("""
            {"Id": "f-1", "Title": "Open CloudFront bucket", "Types": ["TTPs/Discovery", "Effects/Exposure"],
             "AwsAccountId": "123456789012", "Confidence": 40, "UpdatedAt": "2026-01-08T12:00:00Z", "Sample": true,
             "WorkflowState": "ASSIGNED", "Workflow": {"Status": "NEW"}, "UserDefinedFields": {"team": "security one"},
             "Compliance": {"Status": "FAILED", "SecurityControlParameters": [{"Name": "days", "Value": ["90"]}]},
             "FindingProviderFields": {"Severity": {"Label": "HIGH"}, "RelatedFindings": [{"Id": "f-0"}]},
             "Network": {"SourceIpV4": "10.1.2.3", "SourceIpV6": "2001:db8::1", "SourcePort": 443},
             "Remediation": {"Recommendation": {"Text": "Close it"}}, "Note": {"UpdatedAt": "2026-01-09T01:00:00+0100"},
             "ThreatIntelIndicators": [{"Category": "BACKDOOR"}], "Vulnerabilities": [{"FixAvailable": "YES"}],
             "Resources": [
               {"Type": "AwsS3Bucket", "Id": "b", "Tags": {"Department": "Finance"},
                "Details": {"AwsS3Bucket": {"OwnerName": "ada"}, "Other": {"zone": "a"}}},
               {"Type": "AwsEc2Instance", "Id": "i", "Owner": {"Account": {"Id": "1"}},
                "Details": {"AwsEc2Instance": {"VpcId": "vpc-1", "IpV4Addresses": ["10.9.0.1", "10.9.0.2"]}}}]}""");

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', delimiter = '|', textBlock = """
            Type                                    | {"Value": "Effects", "Comparison": "PREFIX"}
            WorkflowState                           | {"Value": "ASSIGNED"}
            WorkflowStatus                          | {"Value": "NEW", "Comparison": "EQUALS"}
            ComplianceStatus                        | {"Value": "PASSED", "Comparison": "NOT_EQUALS"}
            ComplianceSecurityControlParametersName | {"Value": "days"}
            ComplianceSecurityControlParametersValue| {"Value": "90"}
            FindingProviderFieldsSeverityLabel      | {"Value": "HIGH"}
            FindingProviderFieldsRelatedFindingsId  | {"Value": "f-0"}
            RecommendationText                      | {"Value": "Close it"}
            ThreatIntelIndicatorCategory            | {"Value": "BACKDOOR"}
            VulnerabilitiesFixAvailable             | {"Value": "YES"}
            ResourceType                            | {"Value": "AwsEc2Instance"}
            ResourceAwsS3BucketOwnerName            | {"Value": "ada"}
            ResourceAwsEc2InstanceVpcId             | {"Value": "vpc", "Comparison": "PREFIX"}
            ResourceOwnerAccountId                  | {"Value": "1"}
            ResourceTags                            | {"Key": "Department", "Value": "Finance"}
            ResourceTags                            | {"Key": "Team", "Value": "Finance", "Comparison": "NOT_EQUALS"}
            ResourceDetailsOther                    | {"Key": "zone", "Value": "a", "Comparison": "EQUALS"}
            Confidence                              | {"Gte": 40, "Lt": 41}
            NetworkSourcePort                       | {"Eq": 443.0}
            UpdatedAt                               | {"Start": "2026-01-08T12:00:00.000Z", "End": "2026-01-08T13:00:00+01:00"}
            UpdatedAt                               | {"DateRange": {"Value": 2, "Unit": "DAYS"}}
            UpdatedAt                               | {"DateRange": {"Value": 1, "Unit": "DAYS", "Comparison": "OLDER_THAN"}}
            NoteUpdatedAt                           | {"Start": "2026-01-09T00:00:00Z", "End": "2026-01-09T00:00:00Z"}
            NetworkSourceIpV4                       | {"Cidr": "10.1.0.0/16"}
            NetworkSourceIpV6                       | {"Cidr": "2001:db8::/32"}
            ResourceAwsEc2InstanceIpV4Addresses     | {"Cidr": "10.9.0.2/32"}
            Sample                                  | {"Value": true}
            Keyword                                 | {"Value": "cloudfront"}
            """)
    void aFindingMatchesTheAttributeWhereItHoldsIt(String attribute, String filter) {
        assertEquals(true, matches("{\"" + attribute + "\": [" + filter + "]}"));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', delimiter = '|', textBlock = """
            Title                | {"Value": "open", "Comparison": "PREFIX"}
            Title                | {"Value": "Open", "Comparison": "PREFIX_NOT_EQUALS"}
            Type                 | {"Value": "TTPs/Discovery", "Comparison": "NOT_EQUALS"}
            CompanyName          | {"Value": "other", "Comparison": "NOT_EQUALS"}
            ResourceTags         | {"Key": "Department", "Value": "Finance", "Comparison": "NOT_EQUALS"}
            ResourceTags         | {"Key": "Team", "Value": "Finance"}
            Confidence           | {"Gt": 40}
            Criticality          | {"Gte": 0}
            UpdatedAt            | {"DateRange": {"Value": 1, "Unit": "DAYS"}}
            UpdatedAt            | {"DateRange": {"Value": 2, "Unit": "DAYS", "Comparison": "OLDER_THAN"}}
            NetworkSourceIpV4    | {"Cidr": "10.2.0.0/16"}
            NetworkSourceIpV4    | {"Cidr": "::/0"}
            Sample               | {"Value": false}
            Keyword              | {"Value": "lambda"}
            """)
    void aFindingWithAnotherValueOrNoneIsLeftOut(String attribute, String filter) {
        assertEquals(false, matches("{\"" + attribute + "\": [" + filter + "]}"));
    }

    /** "Security Hub CSPM first processes the PREFIX filters, and then the NOT_EQUALS or PREFIX_NOT_EQUALS filters." */
    @Test
    void oneAskedForHasToMatchAndNoExcludedOneMay() {
        String prefixes = """
                {"Title": [{"Value": "Closed", "Comparison": "PREFIX"}, {"Value": "Open", "Comparison": "PREFIX"},
                           {"Value": "%s", "Comparison": "NOT_EQUALS"}]}""";
        assertEquals(true, matches(prefixes.formatted("Open bucket")));
        assertEquals(false, matches(prefixes.formatted("Open CloudFront bucket")));
        assertEquals(false, matches("""
                {"Title": [{"Value": "Open CloudFront bucket"}], "Id": [{"Value": "f-2"}]}"""));
    }

    @Test
    void onlyAutomationRulesMayAskWhatAValueContains() {
        String filters = """
                {"Title": [{"Value": "CloudWatch", "Comparison": "CONTAINS"},
                           {"Value": "CloudFront", "Comparison": "CONTAINS"}],
                 "UserDefinedFields": [{"Key": "team", "Value": "%s", "Comparison": "NOT_CONTAINS"}]}""";
        JsonNode contains = json(filters.formatted("two"));
        assertEquals(true, SecurityHubFindingFilters.matching(contains, NOW, true).test(FINDING));
        assertEquals(false, SecurityHubFindingFilters.matching(json(filters.formatted("one")), NOW, true)
                .test(FINDING));
        assertThrows(AwsException.class, () -> SecurityHubFindingFilters.matching(contains, NOW, false));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"Nonsense\": [{\"Value\": \"a\"}]}",
            "{\"Title\": []}",
            "{\"Title\": [{\"Comparison\": \"EQUALS\"}]}",
            "{\"Title\": [{\"Value\": \"a\", \"Comparison\": \"CONTAINS_WORD\"}]}",
            "{\"Title\": [{\"Value\": \"a\"}, {\"Value\": \"b\", \"Comparison\": \"PREFIX_NOT_EQUALS\"}]}",
            "{\"ResourceTags\": [{\"Value\": \"a\"}]}",
            "{\"ResourceTags\": [{\"Key\": \"k\", \"Value\": \"a\", \"Comparison\": \"PREFIX\"}]}",
            "{\"UpdatedAt\": [{\"Start\": \"yesterday\"}]}",
            "{\"NetworkSourceIpV4\": [{\"Cidr\": \"10.0.0.1\"}]}"
    })
    void aFilterThatSaysNothingClearIsRefused(String filters) {
        AwsException refused = assertThrows(AwsException.class, () -> matches(filters));
        assertEquals("InvalidInputException", refused.getErrorCode());
    }

    @Test
    void filtersThatContainAValueGoWithNoOthers() {
        JsonNode mixed = json("""
                {"Title": [{"Value": "a", "Comparison": "CONTAINS"}, {"Value": "b", "Comparison": "PREFIX"}]}""");
        assertThrows(AwsException.class, () -> SecurityHubFindingFilters.matching(mixed, NOW, true));
    }

    @Test
    void findingsAreOrderedAndGroupedByAnAttribute() {
        JsonNode critical = json("""
                {"Id": "a", "Severity": {"Label": "CRITICAL"}, "Confidence": 9}""");
        JsonNode low = json("""
                {"Id": "b", "Severity": {"Label": "LOW"}, "Confidence": 10}""");
        JsonNode none = json("""
                {"Id": "c"}""");
        assertEquals("cba", ordered("[{\"Field\": \"Id\", \"SortOrder\": \"desc\"}]", low, none, critical));
        assertEquals("bac", ordered("[{\"Field\": \"SeverityLabel\", \"SortOrder\": \"asc\"}]", none, critical, low));
        assertEquals("bac", ordered("[{\"Field\": \"Confidence\", \"SortOrder\": \"desc\"}]", none, critical, low));
        assertEquals(List.of("AwsS3Bucket", "AwsEc2Instance"), SecurityHubFindingFilters.groups(FINDING,
                "ResourceType"));
    }

    private static String ordered(String criteria, JsonNode... findings) {
        return String.join("", List.of(findings).stream().sorted(SecurityHubFindingFilters.order(json(criteria)))
                .map(finding -> finding.path("Id").asString()).toList());
    }

    private static boolean matches(String filters) {
        return SecurityHubFindingFilters.matching(json(filters), NOW, false).test(FINDING);
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
