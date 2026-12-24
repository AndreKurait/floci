package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.DescribeDomainResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeUserProfileResponse;
import software.amazon.awssdk.services.sagemaker.model.SageMakerException;
import software.amazon.awssdk.services.sagemaker.model.Tag;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::SageMaker::Domain} and {@code UserProfile}. */
@QuarkusTest
class SageMakerDomainCloudFormationIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/studio-";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-studio");

    @Test
    void aDomainAndItsProfileChangeWhereTheyAreAndRollBack() {
        Stack created = stack.create(template("one", "\"StudioWebPortal\": \"ENABLED\",", ""));
        String domain = output(created, "Domain");
        String arn = "arn:aws:sagemaker:us-east-1:000000000000:domain/" + domain;
        assertEquals(arn, output(created, "DomainArn"));
        assertEquals(domain, output(created, "DomainId"));
        assertEquals("ada|" + domain, output(created, "Profile"));
        assertEquals(arn.replace(":domain/", ":user-profile/") + "/ada", output(created, "ProfileArn"));
        assertEquals("IAM", domain(domain).authModeAsString());
        assertHas(created, "one");
        assertEquals("ENABLED", profile(domain).userSettings().studioWebPortalAsString());

        stack.update(template("two", "\"DefaultLandingUri\": \"studio::\",",
                CfnStackWaits.failingResourceAfter("Profile")), "UPDATE_ROLLBACK_COMPLETE");
        assertHas(created, "one");
        assertNull(profile(domain).userSettings().defaultLandingUri());

        Stack updated = stack.update(template("two", "", ""), "UPDATE_COMPLETE");
        assertEquals(domain, output(updated, "Domain"));
        assertHas(updated, "two");
        assertEquals("ENABLED", profile(domain).userSettings().studioWebPortalAsString());

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(SageMakerException.class, () -> profile(domain));
        assertThrows(SageMakerException.class, () -> domain(domain));
    }

    @Test
    void aNameInUseIsRefused() {
        String taken = client().createDomain(request -> request.domainName(stack.name()).authMode("IAM")
                .defaultUserSettings(settings -> settings.executionRole(ROLE + "one"))).domainId();
        try {
            CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name(),
                    template("one", "", ""), "ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("already exists"));
            CfnStackWaits.deleteStack(stack.name());
            assertEquals(stack.name(), domain(taken).domainName());
        } finally {
            client().deleteDomain(request -> request.domainId(taken));
        }
    }

    private void assertHas(Stack described, String step) {
        String role = ROLE + step;
        List<Tag> tags = List.of(Tag.builder().key("Step").value(step).build());
        DescribeDomainResponse domain = domain(output(described, "Domain"));
        assertEquals(role, domain.defaultUserSettings().executionRole());
        assertEquals(role, domain.defaultSpaceSettings().executionRole());
        assertEquals(role, domain.domainSettings().rStudioServerProDomainSettings().domainExecutionRoleArn());
        assertEquals(List.of("subnet-" + step), domain.subnetIds());
        assertEquals(tags, tags(domain.domainArn()));
        DescribeUserProfileResponse profile = profile(domain.domainId());
        assertEquals(role, profile.userSettings().executionRole());
        assertEquals(tags, tags(profile.userProfileArn()));
    }

    private List<Tag> tags(String arn) {
        return client().listTags(request -> request.resourceArn(arn)).tags();
    }

    private DescribeDomainResponse domain(String id) {
        return client().describeDomain(request -> request.domainId(id));
    }

    private DescribeUserProfileResponse profile(String domain) {
        return client().describeUserProfile(request -> request.domainId(domain).userProfileName("ada"));
    }

    private SageMakerClient client() {
        return stack.client(SageMakerClient.builder());
    }

    private String template(String step, String userSettings, String more) {
        return """
                {"Resources": {
                  "Domain": {"Type": "AWS::SageMaker::Domain", "Properties": {"DomainName": "%1$s", "AuthMode": "IAM",
                    "DefaultUserSettings": {"ExecutionRole": "%2$s%3$s"},
                    "DefaultSpaceSettings": {"ExecutionRole": "%2$s%3$s"},
                    "DomainSettings": {"RStudioServerProDomainSettings": {"DomainExecutionRoleArn": "%2$s%3$s"}},
                    "VpcId": "vpc-1", "SubnetIds": ["subnet-%3$s"], "Tags": [{"Key": "Step", "Value": "%3$s"}]}},
                  "Profile": {"Type": "AWS::SageMaker::UserProfile", "Properties": {"DomainId": {"Ref": "Domain"},
                    "UserProfileName": "ada", "UserSettings": {%4$s "ExecutionRole": "%2$s%3$s"},
                    "Tags": [{"Key": "Step", "Value": "%3$s"}]}}%5$s},
                 "Outputs": {"Domain": {"Value": {"Ref": "Domain"}}, "Profile": {"Value": {"Ref": "Profile"}},
                  "DomainArn": {"Value": {"Fn::GetAtt": ["Domain", "DomainArn"]}},
                  "DomainId": {"Value": {"Fn::GetAtt": ["Domain", "DomainId"]}},
                  "ProfileArn": {"Value": {"Fn::GetAtt": ["Profile", "UserProfileArn"]}}}}"""
                .formatted(stack.name(), ROLE, step, userSettings, more);
    }
}
