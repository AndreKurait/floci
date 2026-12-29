package io.floci.aws.services.iam;

import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.StsException;
import software.amazon.awssdk.services.sts.model.Tag;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which of a session's tags the next role in a chain inherits: each role reads with Project=session alone. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AssumeRoleTransitiveTagsIntegrationTest {
    private static final String ANY = "\"sts:*\"";
    private static final String POLICY = IamTestPolicies.both(IamTestPolicies.allow(ANY, "*"), IamTestPolicies.allowIf(
            IamTestPolicies.equal("aws:PrincipalTag/Project", "session"), "\"ssm:DescribeParameters\""));

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount foreign = new TestAccount();

    @ParameterizedTest
    @CsvSource({"trust-key-deny, Allowed, Project", "identity-key-deny, Allowed, Project",
            "key-case-condition, Project, Project project"})
    void requestedTransitiveKeysConstrainTrustAndIdentity(String scenario, String allowed, String requested) {
        boolean trust = "trust-key-deny".equals(scenario);
        StsClient user = account.userClient(StsClient.builder(),
                trust ? POLICY : IamTestPolicies.allowIf(onlyKey(allowed), ANY));
        Role role = account.role(
                trust ? IamTestPolicies.trustIf(onlyKey(allowed), account.id(), ANY) : trust(), POLICY);
        AwsSdkErrors.assertAwsError("AccessDenied", 403, () -> assume(user, role, "session", requested.split(" ")));
    }

    /** {@code read} says which hop reads: the first and only one, the second, or the third. */
    @ParameterizedTest
    @CsvSource({"direct, 1, true", "trust-key-allow, 1, true", "one-hop, 2, true", "role-override, 2, true",
            "inherited-not-request-tag, 2, true", "foreign-hop, 2, true", "nontransitive, 2, false",
            "role-tag, 2, false", "two-hops, 3, true"})
    void signedRoleChainRetainsOnlyTransitiveSessionTags(String scenario, int hops, boolean read) {
        boolean tagged = !"role-tag".equals(scenario);
        TestAccount owner = "foreign-hop".equals(scenario) ? foreign : account;
        String trust = owner == foreign ? trust().replace("\"AWS\":\"" + account.id() + "\"",
                "\"AWS\":[\"" + account.id() + "\",\"" + foreign.id() + "\"]") : trust();
        Role first = owner.role("trust-key-allow".equals(scenario)
                ? IamTestPolicies.trustIf(onlyKey("Project"), account.id(), ANY) : trust, POLICY);
        if (!tagged) {
            tag(first, "session");
        }
        String[] transitive = tagged && !"nontransitive".equals(scenario) ? new String[]{"Project"} : new String[0];
        Credentials session = assume(account.userClient(StsClient.builder(), POLICY), first,
                tagged ? "session" : null, transitive);
        owner.client(SsmClient.builder(), session).describeParameters();
        for (int hop = 2; hop <= hops; hop++) {
            Role next = owner.role("inherited-not-request-tag".equals(scenario) ? IamTestPolicies.trustIf(
                    "{\"Null\":{\"aws:RequestTag/Project\":\"true\"}}", account.id(), ANY) : trust, POLICY);
            if ("role-override".equals(scenario)) {
                tag(next, "role");
            }
            session = assume(owner.client(StsClient.builder(), session), next, null);
            SsmClient reader = owner.client(SsmClient.builder(), session);
            if (read) {
                reader.describeParameters();
            } else {
                AwsSdkErrors.assertAwsError("AccessDeniedException", 400, reader::describeParameters);
            }
        }
    }

    /** A role that receives inherited tags must allow TagSession, and no session tag replaces an inherited one. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"inherited-tag-permission, sts:AssumeRole, -, 403",
            "collision, sts:*, Project, 400",
            "case-collision, sts:*, project, 400"})
    void aChainThatWouldLoseAnInheritedTagIsRefused(String scenario, String trusted, String replaced, int status) {
        Role first = account.role(trust(), POLICY);
        Role second = account.role(IamTestPolicies.trust(account.id(), "\"" + trusted + "\""), POLICY);
        Credentials session = assume(account.userClient(StsClient.builder(), POLICY), first, "session", "Project");
        StsClient chained = account.client(StsClient.builder(), session);
        assertEquals(status, assertThrows(StsException.class, () -> chained.assumeRole(request -> request
                .roleArn(second.arn()).roleSessionName("second").tags(replaced == null ? List.of()
                        : List.of(Tag.builder().key(replaced).value("replacement").build()))))
                .statusCode());
    }

    private String trust() {
        return IamTestPolicies.trust(account.id(), ANY);
    }

    private static String onlyKey(String key) {
        return "{\"ForAllValues:StringEquals\":{\"sts:TransitiveTagKeys\":[\"" + key + "\"]}}";
    }

    private void tag(Role role, String project) {
        account.client(IamClient.builder()).tagRole(request -> request.roleName(role.roleName())
                .tags(tag -> tag.key("Project").value(project)));
    }

    private static Credentials assume(StsClient caller, Role role, String project, String... transitive) {
        return caller.assumeRole(request -> request.roleArn(role.arn()).roleSessionName("chain")
                .tags(project == null ? List.of() : List.of(Tag.builder().key("Project").value(project).build()))
                .transitiveTagKeys(transitive)).credentials();
    }
}
