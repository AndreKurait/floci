package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Rule;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a failed update of an {@code AWS::ElasticLoadBalancingV2::ListenerRule} leaves behind, read
 * back through the AWS SDK's DescribeRules and DescribeTags: a rule that took its new priority,
 * conditions, actions and tags goes back to the ones it had when a later resource fails the update,
 * and a rule whose own new actions are refused keeps the priority it had. The rule's transforms follow the template
 * too.
 */
@QuarkusTest
class CloudFormationElbV2ListenerRuleRollbackIntegrationTest {

    private static final String MISSING_GROUP =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/never-created/0123456789abcdef";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-elbv2-rule-rollback");

    // Catches: a failed update left the rule on its new priority, conditions, actions and tags, as the
    // row was unchecked and the engine did not write the previous properties back.
    @Test
    void aLaterFailureGivesTheRuleItsPreviousPriorityConditionsActionsAndTags() {
        Stack created = stack.create(template(10, "/a", "10.0.0.0/8", "Tg1", "a", false));
        String ruleArn = output(created, "RuleArn");
        String firstGroup = output(created, "Tg1Arn");

        stack.update(template(20, "/b", "0.0.0.0/0", "Tg2", "b", true), "UPDATE_ROLLBACK_COMPLETE");

        Rule rule = rule(ruleArn);
        assertEquals("10", rule.priority());
        assertEquals(List.of("/a"), rule.conditions().stream()
                .filter(condition -> "path-pattern".equals(condition.field()))
                .flatMap(condition -> condition.pathPatternConfig().values().stream()).toList());
        assertEquals(List.of("10.0.0.0/8"), rule.conditions().stream()
                .filter(condition -> "source-ip".equals(condition.field()))
                .flatMap(condition -> condition.sourceIpConfig().values().stream()).toList());
        assertEquals(List.of(firstGroup), rule.actions().stream().map(action -> action.targetGroupArn()).toList());
        assertEquals(Map.of("team", "a"), tags(ruleArn));
    }

    // Catches: a rule whose actions were refused after its priority was taken kept the new priority,
    // as the engine puts a resource whose own update failed back as it was and nothing wrote it again.
    @Test
    void aRuleWhoseOwnNewActionsAreRefusedKeepsItsPriority() {
        Stack created = stack.create(template(10, "/a", "10.0.0.0/8", "Tg1", "a", false));
        String ruleArn = output(created, "RuleArn");

        stack.update(template(20, "/a", "10.0.0.0/8", "Tg1", "a", false)
                .replace("\"TargetGroupArn\": {\"Ref\": \"Tg1\"}", "\"TargetGroupArn\": \"" + MISSING_GROUP + "\""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("10", rule(ruleArn).priority());
    }

    // Catches: a rule of a stack took no transforms, and an update that failed left it the ones it had taken.
    @Test
    void theTransformsOfARuleFollowTheTemplateAndGoBackWithAFailedUpdate() {
        String plain = template(10, "/a", "10.0.0.0/8", "Tg1", "a", false);
        String failing = template(10, "/a", "10.0.0.0/8", "Tg1", "a", true);
        String url = transform("url-rewrite", "UrlRewriteConfig", "^/api/(.+)$", "/$1");
        String host = transform("host-header-rewrite", "HostHeaderRewriteConfig", "^(.+)[.]example[.]com$",
                "$1.example.org");
        Stack created = stack.create(withTransforms(plain, url));
        String ruleArn = output(created, "RuleArn");
        assertEquals(List.of("url-rewrite ^/api/(.+)$ /$1"), transforms(ruleArn));

        stack.update(withTransforms(failing, host), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("url-rewrite ^/api/(.+)$ /$1"), transforms(ruleArn));

        stack.update(withTransforms(plain, host + ", " + url), "UPDATE_COMPLETE");
        assertEquals(List.of("host-header-rewrite ^(.+)[.]example[.]com$ $1.example.org",
                "url-rewrite ^/api/(.+)$ /$1"), transforms(ruleArn));

        // AWS documents no effect of removing the property, so the rule keeps them; an empty list takes them off.
        stack.update(template(11, "/a", "10.0.0.0/8", "Tg1", "a", false), "UPDATE_COMPLETE");
        assertEquals(2, transforms(ruleArn).size());
        stack.update(withTransforms(plain, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), transforms(ruleArn));
    }

    // Catches: a rule of a stack dropped the regular expressions of its host-header and http-header conditions.
    @Test
    void theExpressionsOfARuleFollowTheTemplateAndGoBackWithAFailedUpdate() {
        String conditions = """
                {"Field": "host-header", "HostHeaderConfig": {"RegexValues": ["%1$s[.]example"]}},
                {"Field": "http-header", "HttpHeaderConfig": {"HttpHeaderName": "X-Team", "RegexValues": ["%1$s.*"]}},
                {"Field": "path-pattern", "RegexValues": ["/%1$s"]}""";
        Stack created = stack.create(withConditions(false, conditions.formatted("a")));
        String ruleArn = output(created, "RuleArn");
        assertEquals(List.of("a[.]example", "a.*", "/a"), expressions(ruleArn));

        stack.update(withConditions(true, conditions.formatted("b")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("a[.]example", "a.*", "/a"), expressions(ruleArn));

        stack.update(withConditions(false, conditions.formatted("b")), "UPDATE_COMPLETE");
        assertEquals(List.of("b[.]example", "b.*", "/b"), expressions(ruleArn));
    }

    private static String withConditions(boolean laterFails, String conditions) {
        return template(10, "/a", "10.0.0.0/8", "Tg1", "a", laterFails).replace(
                "{\"Field\": \"path-pattern\", \"PathPatternConfig\": {\"Values\": [\"/a\"]}}", conditions);
    }

    private List<String> expressions(String ruleArn) {
        return rule(ruleArn).conditions().stream().flatMap(condition -> switch (condition.field()) {
            case "host-header" -> condition.hostHeaderConfig().regexValues().stream();
            case "http-header" -> condition.httpHeaderConfig().regexValues().stream();
            case "path-pattern" -> condition.pathPatternConfig().regexValues().stream();
            default -> Stream.<String>empty();
        }).toList();
    }

    private static String transform(String type, String config, String regex, String replace) {
        return """
                {"Type": "%s", "%s": {"Rewrites": [{"Regex": "%s", "Replace": "%s"}]}}"""
                .formatted(type, config, regex, replace);
    }

    private static String withTransforms(String template, String transforms) {
        return template.replace("\"Tags\": [", "\"Transforms\": [" + transforms + "], \"Tags\": [");
    }

    /** Each rewrite of the rule's transforms, as its type, expression and replacement. */
    private List<String> transforms(String ruleArn) {
        return rule(ruleArn).transforms().stream().flatMap(transform ->
                (transform.hostHeaderRewriteConfig() != null ? transform.hostHeaderRewriteConfig().rewrites()
                        : transform.urlRewriteConfig().rewrites()).stream()
                        .map(rewrite -> transform.typeAsString() + " " + rewrite.regex() + " " + rewrite.replace()))
                .toList();
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private Rule rule(String ruleArn) {
        return elb().describeRules(request -> request.ruleArns(ruleArn)).rules().getFirst();
    }

    private Map<String, String> tags(String ruleArn) {
        List<Tag> tags = elb().describeTags(request -> request.resourceArns(ruleArn)).tagDescriptions().getFirst().tags();
        return tags.stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static String template(int priority, String path, String sourceIp, String group, String team,
                                   boolean laterFails) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.97.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.97.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.97.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Tg1": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80}},
                  "Tg2": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80}},
                  "Listener": {"Type": "AWS::ElasticLoadBalancingV2::Listener",
                    "Properties": {"LoadBalancerArn": {"Ref": "Lb"}, "Port": 80, "Protocol": "HTTP",
                      "DefaultActions": [{"Type": "fixed-response",
                        "FixedResponseConfig": {"StatusCode": "404", "ContentType": "text/plain"}}]}},
                  "Rule": {"Type": "AWS::ElasticLoadBalancingV2::ListenerRule",
                    "Properties": {"ListenerArn": {"Ref": "Listener"}, "Priority": %d,
                      "Conditions": [
                        {"Field": "path-pattern", "PathPatternConfig": {"Values": ["%s"]}},
                        {"Field": "source-ip", "SourceIpConfig": {"Values": ["%s"]}}],
                      "Actions": [{"Type": "forward", "TargetGroupArn": {"Ref": "%s"}}],
                      "Tags": [{"Key": "team", "Value": "%s"}]}}
                  %s
                }, "Outputs": {"RuleArn": {"Value": {"Ref": "Rule"}}, "Tg1Arn": {"Value": {"Ref": "Tg1"}}}}
                """.formatted(priority, path, sourceIp, group, team,
                laterFails ? CfnStackWaits.failingResourceAfter("Rule") : "");
    }
}
