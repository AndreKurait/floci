package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ses.SesReceiptRuleService;
import io.floci.aws.services.ses.SesTemplateService;
import io.floci.aws.services.ses.model.EmailTemplate;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SES email templates and receipt rule sets in a stack. */
@QuarkusTest
class CloudFormationSesTemplateIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    SesTemplateService templates;
    @Inject
    SesReceiptRuleService ruleSets;

    private final String stackName = "cfn-ses-" + UUID.randomUUID().toString().substring(0, 13);
    private CloudFormationClient cfn;

    @BeforeEach
    void client() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClient() {
        cfn.close();
    }

    @Test
    void aTemplateIsMadeChangedReplacedAndRemovedWithTheStack() {
        String before = "\"SubjectPart\": \"Hello {{name}}\", \"TextPart\": \"text\", \"HtmlPart\": \"<p>html</p>\"";
        String oldTags = "{\"Key\": \"stage\", \"Value\": \"old\"}, {\"Key\": \"dropped\", \"Value\": \"x\"}";
        String after = "\"SubjectPart\": \"Bye\", \"HtmlPart\": \"<p>new</p>\"";
        String newTags = "{\"Key\": \"stage\", \"Value\": \"new\"}";
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template(before, oldTags, ""), "CREATE_COMPLETE");
        String name = CfnStackWaits.output(stack, "Ref");
        assertThat(name, startsWith(stackName + "-It-"));
        assertEquals(name, CfnStackWaits.output(stack, "Id"));
        assertBefore(name);

        CfnStackWaits.updateStack(cfn, stackName, template(after, newTags, CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(name);

        CfnStackWaits.updateStack(cfn, stackName, template(after, newTags, ""), "UPDATE_COMPLETE");
        EmailTemplate updated = templates.getTemplate(name, REGION);
        assertEquals("Bye", updated.getSubject());
        assertNull(updated.getTextPart());
        assertEquals("<p>new</p>", updated.getHtmlPart());
        assertEquals(Map.of("stage", "new"), tags(updated));

        String named = "\"TemplateName\": \"" + stackName + "-named\", " + after;
        CfnStackWaits.updateStack(cfn, stackName, template(named, newTags, CfnStackWaits.failingResourceAfter("It")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(templates.find(stackName + "-named", REGION).isEmpty());
        assertTrue(templates.find(name, REGION).isPresent());
        CfnStackWaits.updateStack(cfn, stackName, template(named, newTags, ""), "UPDATE_COMPLETE");
        assertTrue(templates.find(stackName + "-named", REGION).isPresent());
        assertTrue(templates.find(name, REGION).isEmpty());

        CfnStackWaits.deleteStack(cfn, stackName);
        assertTrue(templates.find(stackName + "-named", REGION).isEmpty());
    }

    private void assertBefore(String name) {
        EmailTemplate template = templates.getTemplate(name, REGION);
        assertEquals("Hello {{name}}", template.getSubject());
        assertEquals("text", template.getTextPart());
        assertEquals("<p>html</p>", template.getHtmlPart());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(template));
    }

    private static Map<String, String> tags(EmailTemplate template) {
        return template.getTags().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static String template(String parts, String tags, String more) {
        return """
                {"Resources": {"It": {"Type": "AWS::SES::Template",
                    "Properties": {"Template": {%s}, "Tags": [%s]}}%s},
                 "Outputs": {"Ref": {"Value": {"Ref": "It"}}, "Id": {"Value": {"Fn::GetAtt": ["It", "Id"]}}}}"""
                .formatted(parts, tags, more);
    }

    @Test
    void aTemplateNeedsASubject() {
        CfnStackWaits.createStack(cfn, stackName, "{\"Resources\": {\"It\": {\"Type\": \"AWS::SES::Template\"}}}",
                "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString("The subject must be specified."));
        CfnStackWaits.deleteStack(cfn, stackName);
    }

    @Test
    void aRuleSetHoldsTheRulesOfTheStackAndGoesWithIt() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, ruleSet(""), "CREATE_COMPLETE");
        String first = CfnStackWaits.output(stack, "Set");
        assertEquals("rule", ruleSets.describeReceiptRuleSet(first, REGION).getRules().getFirst().getName());

        String second = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                ruleSet(", \"Properties\": {\"RuleSetName\": \"" + stackName + "-named\"}"), "UPDATE_COMPLETE"), "Set");
        assertNotEquals(first, second);
        assertEquals("rule", ruleSets.describeReceiptRuleSet(second, REGION).getRules().getFirst().getName());
        assertTrue(ruleSets.listReceiptRuleSets(REGION).stream().noneMatch(set -> first.equals(set.getName())));

        CfnStackWaits.deleteStack(cfn, stackName);
        assertTrue(ruleSets.listReceiptRuleSets(REGION).stream().noneMatch(set -> second.equals(set.getName())));
    }

    private static String ruleSet(String properties) {
        return """
                {"Resources": {"Set": {"Type": "AWS::SES::ReceiptRuleSet"%s},
                    "Rule": {"Type": "AWS::SES::ReceiptRule", "Properties": {"RuleSetName": {"Ref": "Set"},
                        "Rule": {"Name": "rule", "Enabled": true}}}},
                 "Outputs": {"Set": {"Value": {"Ref": "Set"}}}}""".formatted(properties);
    }
}
