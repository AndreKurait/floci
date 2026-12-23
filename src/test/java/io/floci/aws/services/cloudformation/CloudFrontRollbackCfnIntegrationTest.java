package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.DistributionTenant;
import software.amazon.awssdk.services.cloudfront.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failed update of an {@code AWS::CloudFront::Function} and of an
 * {@code AWS::CloudFront::DistributionTenant} leaves behind, read back through the AWS SDK: a later
 * resource fails the update after the function took other code and a tag, and after the tenant took
 * another domain, was disabled and took other tags and parameters, and the rollback gives back what the
 * previous template declared.
 */
@QuarkusTest
class CloudFrontRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-cloudfront-rollback");

    // Catches: a function whose update published other code to the live stage and took another tag
    // served that code after the rollback, so viewers kept running the failed update's request handler.
    @Test
    void aLaterFailureGivesTheFunctionItsPreviousLiveCodeAndTags() {
        String name = "cfn-rb-fn-" + Long.toString(System.nanoTime(), 36);
        Stack created = stack.create(functionTemplate(name, "blue", ""));
        String arn = output(created, "FunctionArn");

        stack.update(functionTemplate(name, "green", CfnStackWaits.failingResourceAfter("Fn")),
                "UPDATE_ROLLBACK_COMPLETE");

        CloudFrontClient cloudFront = cloudFront();
        assertEquals(code("blue"),
                cloudFront.getFunction(request -> request.name(name).stage("LIVE")).functionCode().asUtf8String());
        assertEquals(code("blue"), cloudFront.getFunction(request -> request.name(name).stage("DEVELOPMENT"))
                .functionCode().asUtf8String());
        assertEquals(List.of("blue"), tagValues(cloudFront, arn));
    }

    // Catches: a tenant whose update changed its domain, disabled it and replaced its tags and parameters
    // kept all of that after the rollback, so the tenant stayed switched off on the failed update's domain.
    @Test
    void aLaterFailureGivesTheTenantItsPreviousDomainStateTagsAndParameters() {
        String suffix = Long.toString(System.nanoTime(), 36);
        Stack created = stack.create(tenantTemplate(suffix, "acme-" + suffix, true, "blue", "/a", ""));
        String tenantId = output(created, "TenantId");

        stack.update(tenantTemplate(suffix, "other-" + suffix, false, "green", "/b",
                CfnStackWaits.failingResourceAfter("Tenant")), "UPDATE_ROLLBACK_COMPLETE");

        CloudFrontClient cloudFront = cloudFront();
        DistributionTenant restored = cloudFront.getDistributionTenant(request -> request.identifier(tenantId))
                .distributionTenant();
        assertTrue(restored.enabled());
        assertEquals(List.of("acme-" + suffix + ".example.com"),
                restored.domains().stream().map(domain -> domain.domain()).toList());
        assertEquals(1, restored.parameters().size());
        assertEquals("origin_path", restored.parameters().getFirst().name());
        assertEquals("/a", restored.parameters().getFirst().value());
        assertEquals(List.of("blue"), tagValues(cloudFront, restored.arn()));
    }

    private CloudFrontClient cloudFront() {
        return stack.client(CloudFrontClient.builder());
    }

    private static List<String> tagValues(CloudFrontClient cloudFront, String arn) {
        return cloudFront.listTagsForResource(request -> request.resource(arn)).tags().items().stream()
                .map(Tag::value).toList();
    }

    private static String code(String version) {
        return "function handler(event) { return event.request; } // " + version;
    }

    private static String functionTemplate(String name, String version, String failing) {
        return """
                {
                  "Resources": {
                    "Fn": {
                      "Type": "AWS::CloudFront::Function",
                      "Properties": {
                        "Name": "%s",
                        "AutoPublish": true,
                        "FunctionCode": "%s",
                        "FunctionConfig": {"Comment": "%s", "Runtime": "cloudfront-js-2.0"},
                        "Tags": [{"Key": "Env", "Value": "%s"}]
                      }
                    }%s
                  },
                  "Outputs": {
                    "FunctionArn": {"Value": {"Fn::GetAtt": "Fn.FunctionARN"}}
                  }
                }
                """.formatted(name, code(version), version, version, failing);
    }

    private static String tenantTemplate(String suffix, String domainLabel, boolean enabled, String env,
                                         String originPath, String failing) {
        return """
                {
                  "Resources": {
                    "Dist": {
                      "Type": "AWS::CloudFront::Distribution",
                      "Properties": {
                        "DistributionConfig": {
                          "Enabled": true,
                          "ConnectionMode": "tenant-only",
                          "Origins": [{"Id": "origin1", "DomainName": "example-bucket.s3.us-east-1.amazonaws.com",
                                       "S3OriginConfig": {"OriginAccessIdentity": ""}}],
                          "DefaultCacheBehavior": {"TargetOriginId": "origin1",
                                                   "ViewerProtocolPolicy": "redirect-to-https",
                                                   "CachePolicyId": "658327ea-f89d-4fab-a63d-7e88639e58f6"}
                        }
                      }
                    },
                    "Tenant": {
                      "Type": "AWS::CloudFront::DistributionTenant",
                      "Properties": {
                        "DistributionId": {"Ref": "Dist"},
                        "Name": "cfn-rb-tenant-%s",
                        "Domains": ["%s.example.com"],
                        "Enabled": %s,
                        "Tags": [{"Key": "Env", "Value": "%s"}],
                        "Parameters": [{"Name": "origin_path", "Value": "%s"}]
                      }
                    }%s
                  },
                  "Outputs": {
                    "TenantId": {"Value": {"Fn::GetAtt": "Tenant.Id"}}
                  }
                }
                """.formatted(suffix, domainLabel, enabled, env, originPath, failing);
    }
}
