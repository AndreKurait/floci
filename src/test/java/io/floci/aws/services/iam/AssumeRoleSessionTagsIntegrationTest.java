package io.floci.aws.services.iam;

import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;
import software.amazon.awssdk.services.sts.model.StsException;
import software.amazon.awssdk.services.sts.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which session tags AWS STS takes, and what the session's requests are authorized by then. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AssumeRoleSessionTagsIntegrationTest {
    private static final String PROJECT_REQUESTED = IamTestPolicies.equal("aws:RequestTag/Project", "session");
    private static final String TAGGED = "[\"sts:AssumeRole\",\"sts:TagSession\"]";

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount foreign = new TestAccount();

    /** The role itself has the tag Project=role; {@code project} is what its policy asks of the session's requests. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "untagged, -, role, true", "attached-role, -, role, true", "invalid-signature, SignatureDoesNotMatch, -, -",
            "missing-tag-permission, AccessDenied, -, -", "explicit-tag-deny, AccessDenied, -, -",
            "request-tag-condition, -, session, true", "session-tag-grant, -, session, true",
            "session-tag-override, -, role, false", "identity-tag-missing, AccessDenied, -, -",
            "identity-tag-deny, AccessDenied, -, -", "identity-request-tag, -, session, true",
            "foreign-session-tag, -, session, true", "case-override, -, role, false", "empty-value, -, '', true",
            "invalid-key, ValidationError, -, -", "duplicate-key, InvalidParameterValue, -, -",
            "direct-tag-grant, -, session, true"})
    void signedSessionTagContract(String scenario, String refusal, String project, Boolean reads) {
        AccessKey user = account.user(switch (scenario) {
            case "identity-tag-missing", "direct-tag-grant" -> IamTestPolicies.allow("\"sts:AssumeRole\"", "*");
            case "identity-tag-deny" -> IamTestPolicies.allowAllBut("sts:TagSession", "*", "sts:*");
            case "identity-request-tag" -> IamTestPolicies.allowIf(PROJECT_REQUESTED, "\"sts:*\"");
            default -> IamTestPolicies.allow("\"sts:*\"", "*");
        });
        String trust = switch (scenario) {
            case "missing-tag-permission", "untagged" -> IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\"");
            case "request-tag-condition" -> IamTestPolicies.trustIf(PROJECT_REQUESTED, account.id(), TAGGED);
            case "explicit-tag-deny" -> IamTestPolicies.both(IamTestPolicies.trust(account.id(), TAGGED),
                    IamTestPolicies.deny(IamTestPolicies.trust(account.id(), "\"sts:TagSession\"")));
            case "direct-tag-grant" -> IamTestPolicies.trust(
                    "arn:aws:iam::" + account.id() + ":user/" + user.userName(), TAGGED);
            default -> IamTestPolicies.trust(account.id(), TAGGED);
        };
        TestAccount owner = "foreign-session-tag".equals(scenario) ? foreign : account;
        Role role = owner.role(trust, IamTestPolicies.allowIf(
                IamTestPolicies.equal("aws:PrincipalTag/Project", project), "\"ssm:DescribeParameters\""));
        IamClient iam = owner.client(IamClient.builder());
        iam.tagRole(request -> request.roleName(role.roleName()).tags(tag -> tag.key("Project").value("role")));
        StsClient sts = account.client(StsClient.builder(), AwsBasicCredentials.create(user.accessKeyId(),
                "invalid-signature".equals(scenario) ? "wrong-secret" : user.secretAccessKey()));
        AssumeRoleRequest request = AssumeRoleRequest.builder().roleArn(role.arn()).roleSessionName("tags")
                .tags(switch (scenario) {
                    case "untagged", "attached-role" -> List.of();
                    case "invalid-key" -> List.of(tag("", "session"));
                    case "case-override" -> List.of(tag("project", "session"));
                    case "empty-value" -> List.of(tag("Project", ""));
                    case "duplicate-key" -> List.of(tag("Project", "session"), tag("project", "other"));
                    default -> List.of(tag("Project", "session"));
                }).build();
        if (refusal != null) {
            assertEquals(refusal, assertThrows(StsException.class, () -> sts.assumeRole(request))
                    .awsErrorDetails().errorCode());
        } else {
            SsmClient session = account.client(SsmClient.builder(), sts.assumeRole(request).credentials());
            if (reads) {
                session.describeParameters();
            } else {
                AwsSdkErrors.assertAwsError("AccessDeniedException", 400, session::describeParameters);
            }
        }
        assertEquals(Map.of("Project", "role"), iam.listRoleTags(list -> list.roleName(role.roleName())).tags().stream()
                .collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value())));
    }

    @ParameterizedTest
    @CsvSource({"Tags.member.3, 200", "tags.member.1, 403", "Tag.member.1, 403", "Tags.other.1, 403"})
    void signedTrustAndIdentityConditionsIgnoreUnconsumedTagSpellings(String spelling, int status) throws Exception {
        AccessKey user = account.user(IamTestPolicies.allowIf(PROJECT_REQUESTED, "\"sts:*\""));
        String role = account.role(IamTestPolicies.trust(account.id(), "\"sts:*\""),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT).arn();
        assertEquals(status, SignedRestRequests.query(AwsTestClients.endpoint(), AwsRequestSigner.signedAs(
                        user.accessKeyId(), user.secretAccessKey(), "sts"), "AssumeRole", "2011-06-15",
                Map.of("RoleSessionName", "shape-check", "RoleArn", role,
                        spelling + ".Key", "Project", spelling + ".Value", "session")).statusCode());
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }
}
