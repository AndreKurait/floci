package io.floci.aws.services.s3;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.s3.S3Service.WebsiteResolution.RedirectByRule;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import io.floci.aws.services.s3.model.WebsiteRoutingRule.Condition;
import io.floci.aws.services.s3.model.WebsiteRoutingRule.Redirect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class S3WebsiteRoutingRulesTest {

    private static final String OLD = "<Condition><KeyPrefixEquals>old/</KeyPrefixEquals></Condition>";

    @Test
    void theRulesAreAnsweredAsTheyWereSent() {
        String rules = "<RoutingRules>"
                + "<RoutingRule>" + OLD + "<Redirect><ReplaceKeyPrefixWith>new/</ReplaceKeyPrefixWith></Redirect>"
                + "</RoutingRule>"
                + "<RoutingRule><Condition><KeyPrefixEquals>a &amp; b</KeyPrefixEquals>"
                + "<HttpErrorCodeReturnedEquals>404</HttpErrorCodeReturnedEquals></Condition>"
                + "<Redirect><Protocol>https</Protocol><HostName>example.com</HostName>"
                + "<ReplaceKeyWith>gone.html</ReplaceKeyWith><HttpRedirectCode>302</HttpRedirectCode></Redirect>"
                + "</RoutingRule>"
                + "<RoutingRule><Redirect></Redirect></RoutingRule>"
                + "</RoutingRules>";

        XmlBuilder answer = new XmlBuilder();
        S3WebsiteRoutingRules.append(answer, read(rules));

        assertEquals(rules, answer.build());
    }

    @Test
    void aConfigurationWithoutRulesHasNone() {
        assertNull(read("<IndexDocument><Suffix>index.html</Suffix></IndexDocument>"));
    }

    @Test
    void theRulesSurviveARestart() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        WebsiteConfiguration configuration = new WebsiteConfiguration("index.html", null);
        configuration.setRoutingRules(List.of(
                rule(new Condition("old/", 404), new Redirect("https", "example.com", "new/", null, 302)),
                rule(null, new Redirect(null, null, null, "page.html", null))));

        WebsiteConfiguration read = mapper.readValue(mapper.writeValueAsString(configuration),
                WebsiteConfiguration.class);

        assertEquals(configuration.getRoutingRules(), read.getRoutingRules());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "<RoutingRule>" + OLD + "</RoutingRule>",
            "<RoutingRule><Condition><KeyPrefixEqualTo>old/</KeyPrefixEqualTo></Condition><Redirect/></RoutingRule>",
            "<RoutingRule><Redirect><ReplaceKey>a</ReplaceKey></Redirect></RoutingRule>",
            "<RoutingRule><Redirect><HttpRedirectCode>30x</HttpRedirectCode></Redirect></RoutingRule>",
            "<RoutingRule><Condition><HttpErrorCodeReturnedEquals>abc</HttpErrorCodeReturnedEquals></Condition>"
                    + "<Redirect/></RoutingRule>",
    })
    void rulesTheSchemaDoesNotAllowAreMalformed(String rules) {
        assertRefused("MalformedXML",
                "The XML you provided was not well-formed or did not validate against our published schema",
                () -> read("<RoutingRules>" + rules + "</RoutingRules>"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            <Condition/><Redirect/> | Condition cannot be empty. To redirect all requests without a condition, the \
            condition element shouldn't be present.
            <Condition><HttpErrorCodeReturnedEquals>399</HttpErrorCodeReturnedEquals></Condition><Redirect/> | The \
            provided HTTP error code (399) is not valid. Valid codes are 4XX or 5XX.
            <Condition><HttpErrorCodeReturnedEquals/></Condition><Redirect/> | The provided HTTP error code (0) is \
            not valid. Valid codes are 4XX or 5XX.
            <Redirect><HttpRedirectCode>300</HttpRedirectCode></Redirect> | The provided HTTP redirect code (300) is \
            not valid. Valid codes are 3XX except 300.
            <Redirect><Protocol>HTTPS</Protocol><HttpRedirectCode>200</HttpRedirectCode></Redirect> | Invalid \
            protocol, protocol can be http or https. If not defined the protocol will be selected automatically.
            <Redirect><HostName/></Redirect> | The HostName cannot be blank. To redirect within the same domain, the \
            element should not be present.
            <Redirect><HostName>a b.example.com</HostName></Redirect> | The HostName cannot contain spaces.
            <Redirect><ReplaceKeyWith>a</ReplaceKeyWith><ReplaceKeyPrefixWith>b</ReplaceKeyPrefixWith></Redirect> | \
            You can only define ReplaceKeyPrefix or ReplaceKey but not both.
            """)
    void valuesS3DoesNotTakeAreInvalid(String rule, String message) {
        List<WebsiteRoutingRule> rules = read("<RoutingRules><RoutingRule>" + rule + "</RoutingRule></RoutingRules>");

        assertRefused("InvalidRequest", message, () -> S3WebsiteRoutingRules.validate(rules));
    }

    @Test
    void aConfigurationHoldsAtMostFiftyRules() {
        WebsiteRoutingRule rule = rule(null, new Redirect(null, null, null, "page.html", null));

        assertDoesNotThrow(() -> S3WebsiteRoutingRules.validate(Collections.nCopies(50, rule)));
        assertRefused("InvalidRequest", "51 routing rules provided, the number of routing rules in a website "
                        + "configuration is limited to 50.",
                () -> S3WebsiteRoutingRules.validate(Collections.nCopies(51, rule)));
    }

    @Test
    void theFirstRuleARequestMeetsApplies() {
        List<WebsiteRoutingRule> rules = List.of(
                rule(new Condition("docs/old/", null), new Redirect(null, null, "archive/", null, 302)),
                rule(new Condition("docs/", null), new Redirect("https", "example.com", "documents/", null, null)));

        assertEquals(new RedirectByRule(null, null, "archive/a%20b.html", 302),
                S3WebsiteRoutingRules.match(rules, "docs/old/a b.html", null));
        assertEquals(new RedirectByRule("https", "example.com", "documents/a.html", 301),
                S3WebsiteRoutingRules.match(rules, "docs/a.html", null));
        assertNull(S3WebsiteRoutingRules.match(rules, "images/a.png", null));
    }

    @Test
    void aRuleForAnErrorAppliesOnlyToThatError() {
        List<WebsiteRoutingRule> rules = List.of(
                rule(new Condition("app/", 404), new Redirect(null, null, null, "app/index.html", null)),
                rule(new Condition(null, 403), new Redirect(null, "example.com", null, null, null)));

        assertNull(S3WebsiteRoutingRules.match(rules, "app/route", null));
        assertEquals(new RedirectByRule(null, null, "app/index.html", 301),
                S3WebsiteRoutingRules.match(rules, "app/route", 404));
        assertNull(S3WebsiteRoutingRules.match(rules, "other", 404));
        assertEquals(new RedirectByRule(null, "example.com", "app/route", 301),
                S3WebsiteRoutingRules.match(rules, "app/route", 403));
    }

    @Test
    void aReplacementKeepsItsQueryAndFragment() {
        List<WebsiteRoutingRule> rules = List.of(rule(null, new Redirect(null, null, "#!/", null, null)));

        assertEquals("#!/a%23b", S3WebsiteRoutingRules.match(rules, "a#b", null).path());
    }

    private static WebsiteRoutingRule rule(Condition condition, Redirect redirect) {
        return new WebsiteRoutingRule(condition, redirect);
    }

    private static List<WebsiteRoutingRule> read(String members) {
        return S3WebsiteRoutingRules.read("<WebsiteConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + members + "</WebsiteConfiguration>");
    }
}
