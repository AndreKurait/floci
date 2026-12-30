package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code Tags} of a load balancer and a target group, followed through stack updates. */
@QuarkusTest
class CloudFormationElbV2TagsIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-elbv2-tags");

    @Test
    void anUpdateChangesTheTagsTheStackDeclares() {
        List<String> arns = arns(stack.create(template(Map.of("team", "a", "stage", "dev"), "")));
        elb().addTags(r -> r.resourceArns(arns).tags(Tag.builder().key("outside").value("1").build()));

        stack.update(template(Map.of("team", "b", "cost", "42"), ""), "UPDATE_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("team", "b", "cost", "42", "outside", "1"), tags(arn));
        }

        stack.update(template(Map.of(), ""), "UPDATE_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("outside", "1"), tags(arn));
        }
    }

    @Test
    void aFailedUpdatePutsTheTagsBack() {
        List<String> arns = arns(stack.create(template(Map.of("team", "a", "stage", "dev"), "")));

        stack.update(template(Map.of("team", "b", "cost", "42"), CfnStackWaits.failingResourceAfter("Tg")),
                "UPDATE_ROLLBACK_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("team", "a", "stage", "dev"), tags(arn));
        }

        stack.update(template(Map.of("team", "a"), ""), "UPDATE_COMPLETE");

        for (String arn : arns) {
            assertEquals(Map.of("team", "a"), tags(arn));
        }
    }

    private static List<String> arns(Stack created) {
        return List.of(CfnStackWaits.output(created, "LbArn"), CfnStackWaits.output(created, "TgArn"));
    }

    /** The tags without the ones CloudFormation gives each resource of a stack. */
    private Map<String, String> tags(String arn) {
        return elb().describeTags(r -> r.resourceArns(arn)).tagDescriptions().getFirst().tags().stream()
                .filter(tag -> !tag.key().startsWith("aws:cloudformation:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private static String template(Map<String, String> tags, String laterResource) {
        String declared = tags.isEmpty() ? "" : tags.entrySet().stream()
                .map(tag -> "{\"Key\": \"%s\", \"Value\": \"%s\"}".formatted(tag.getKey(), tag.getValue()))
                .collect(Collectors.joining(", ", ", \"Tags\": [", "]"));
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.93.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.93.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.93.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]%1$s}},
                  "Tg": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "DependsOn": "Lb",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "Protocol": "HTTP", "Port": 80%1$s}}%2$s
                }, "Outputs": {"LbArn": {"Value": {"Ref": "Lb"}}, "TgArn": {"Value": {"Ref": "Tg"}}}}
                """.formatted(declared, laterResource);
    }
}
