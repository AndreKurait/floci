package io.floci.aws.services.organizations;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

/**
 * Organizations' operations are checked on the root, OU, account or policy they name by an id that may be any of
 * them: AttachPolicy needs "the Amazon Resource Name (ARN) of the specified policy and the ARN of the root, OU, or
 * account that you want to attach the policy to" (AWS Organizations User Guide, Attaching organization policies).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class OrganizationsResourceIamIntegrationTest {

    private static final String MANAGEMENT = "868686868686";
    private static final String TAGS = ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    private final String user = "org-" + UUID.randomUUID().toString().substring(0, 8);
    private String caller;
    private String arns;
    private String root;
    private String own;
    private String other;
    private String member;

    @BeforeAll
    static void readAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createAnOrganizationWithTwoUnitsAndAUser() {
        caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam(), user).accessKeyId();
        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200);
        ValidatableResponse roots = call(MANAGEMENT, "ListRoots", "{}").statusCode(200);
        root = roots.extract().path("Roots[0].Id");
        // arn:aws:organizations::<account>:root/o-<organization>/r-<root>
        String organization = roots.extract().<String>path("Roots[0].Arn").split("/")[1];
        arns = "arn:aws:organizations::" + MANAGEMENT + ":%s/" + organization + "/";
        own = organizations.createOu(MANAGEMENT, root, "own");
        other = organizations.createOu(MANAGEMENT, root, "other");
        member = organizations.createAccount(MANAGEMENT, "member@example.com", "Member");
    }

    @AfterEach
    void deleteTheOrganization() {
        organizations.cleanup();
    }

    @Test
    void aPolicyIsAttachedAndDetachedOnlyWhereTheCallerMay() {
        call(MANAGEMENT, "EnablePolicyType", "{\"RootId\":\"" + root + "\",\"PolicyType\":\"TAG_POLICY\"}").statusCode(200);
        String policy = call(MANAGEMENT, "CreatePolicy", """
                {"Name":"tags","Description":"","Type":"TAG_POLICY","Content":"{\\"tags\\":{}}"}""")
                .statusCode(200).extract().path("Policy.PolicySummary.Id");
        call(MANAGEMENT, "AttachPolicy", attaching(policy, other)).statusCode(200);
        try {
            allow(arn("policy", "*"), arn("ou", own));
            for (String target : List.of(root, member)) {
                refused("AttachPolicy", target, attaching(policy, target));
            }
            refused("DetachPolicy", other, attaching(policy, other));
            refused("ListPoliciesForTarget", other, naming("TargetId", other, ",\"Filter\":\"TAG_POLICY\""));
            call(MANAGEMENT, "ListTargetsForPolicy", naming("PolicyId", policy, "")).statusCode(200)
                    .body("Targets.TargetId", equalTo(List.of(other)));
            call(caller, "AttachPolicy", attaching(policy, own)).statusCode(200);
            call(caller, "DetachPolicy", attaching(policy, own)).statusCode(200);
        } finally {
            call(MANAGEMENT, "DetachPolicy", attaching(policy, other));
            call(MANAGEMENT, "DeletePolicy", naming("PolicyId", policy, "")).statusCode(200);
        }
    }

    @Test
    void anAccountIsMovedOnlyBetweenParentsTheCallerMayUse() {
        allow(arn("account", member), arn("root", root), arn("ou", own));
        refused("MoveAccount", other, moving(root, other));
        call(MANAGEMENT, "ListParents", naming("ChildId", member, "")).statusCode(200)
                .body("Parents[0].Id", equalTo(root));
        call(caller, "MoveAccount", moving(root, own)).statusCode(200);
        call(MANAGEMENT, "MoveAccount", moving(own, other)).statusCode(200);
        refused("MoveAccount", other, moving(other, own));
        call(MANAGEMENT, "ListAccountsForParent", naming("ParentId", other, "")).statusCode(200)
                .body("Accounts.Id", equalTo(List.of(member)));
    }

    @Test
    void aTagCallIsCheckedOnWhatItsResourceIdNamesAndOnItsTags() {
        String resourcePolicy = call(MANAGEMENT, "PutResourcePolicy", """
                {"Content":"{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Effect\\":\\"Allow\\",\\"Principal\\":\
                {\\"AWS\\":\\"%s\\"},\\"Action\\":\\"organizations:DescribeOrganization\\",\\"Resource\\":\\"*\\"}]}"}\
                """.formatted(member)).statusCode(200).extract().path("ResourcePolicy.ResourcePolicySummary.Id");
        allow(arn("ou", own));
        for (String resource : List.of(other, root, member, resourcePolicy)) {
            refused("TagResource", resource, naming("ResourceId", resource, TAGS));
            refused("UntagResource", resource, naming("ResourceId", resource, ",\"TagKeys\":[\"team\"]"));
            refused("ListTagsForResource", resource, naming("ResourceId", resource, ""));
        }
        call(caller, "TagResource", naming("ResourceId", own, TAGS)).statusCode(200);
        call(caller, "ListTagsForResource", naming("ResourceId", own, "")).statusCode(200)
                .body("Tags.Value", equalTo(List.of("red")));

        policy(statement("Allow", "organizations:*", "*") + """
                ,{"Effect":"Deny","Action":"organizations:UntagResource","Resource":"*",\
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"red"}}}""");
        refused("UntagResource", own, naming("ResourceId", own, ",\"TagKeys\":[\"team\"]"));
        call(caller, "TagResource", naming("ResourceId", other, TAGS)).statusCode(200);
    }

    @Test
    void aListingIsCheckedOnTheParentOrChildItNames() {
        allow(arn("ou", own));
        for (String operation : List.of("ListAccountsForParent", "ListOrganizationalUnitsForParent")) {
            refused(operation, other, naming("ParentId", other, ""));
            refused(operation, root, naming("ParentId", root, ""));
            call(caller, operation, naming("ParentId", own, "")).statusCode(200);
        }
        refused("ListChildren", root, naming("ParentId", root, ",\"ChildType\":\"ACCOUNT\""));
        call(caller, "ListChildren", naming("ParentId", own, ",\"ChildType\":\"ACCOUNT\"")).statusCode(200)
                .body("Children", empty());
        refused("ListParents", member, naming("ChildId", member, ""));
        call(caller, "ListParents", naming("ChildId", own, "")).statusCode(200).body("Parents.Id", hasItem(root));
    }

    @Test
    void anAccountIsInvitedOnlyWhereTheCallerMayInviteThatOne() {
        String invited = "868686860001";
        allow(arn("account", invited));
        for (String target : List.of("{\"Type\":\"ACCOUNT\",\"Id\":\"868686860002\"}", "{\"Id\":\"868686860002\"}")) {
            refused("InviteAccountToOrganization", "868686860002", "{\"Target\":" + target + "}");
        }
        call(caller, "InviteAccountToOrganization", "{\"Target\":{\"Type\":\"ACCOUNT\",\"Id\":\"" + invited + "\"}}")
                .statusCode(200).body("Handshake.Parties.Id", hasItem(invited));
        // An email address says no account, so no statement on one account allows inviting it.
        call(caller, "InviteAccountToOrganization", "{\"Target\":{\"Type\":\"EMAIL\",\"Id\":\"new@example.com\"}}")
                .statusCode(400).body("__type", containsString("AccessDeniedException"));
        policy(statement("Allow", "organizations:*", "*") + ","
                + statement("Deny", "organizations:InviteAccountToOrganization", arn("account", "868686860002")));
        refused("InviteAccountToOrganization", "868686860002",
                "{\"Target\":{\"Type\":\"ACCOUNT\",\"Id\":\"868686860002\"}}");
        call(caller, "InviteAccountToOrganization", "{\"Target\":{\"Type\":\"EMAIL\",\"Id\":\"new@example.com\"}}")
                .statusCode(200);
    }

    @Test
    void aUnitIsCreatedOnlyInAParentTheCallerMayUse() {
        allow(arn("ou", "*"));
        refused("CreateOrganizationalUnit", root, naming("ParentId", root, ",\"Name\":\"new\""));
        call(caller, "CreateOrganizationalUnit", naming("ParentId", own, ",\"Name\":\"new\"")).statusCode(200);
    }

    @Test
    void aDelegatedAdministratorReadsTheOrganizationAndAnotherMemberOnlyItsOwnEffectivePolicy() {
        String reader = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(member, "iam"), user).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(member, "iam"), user,
                "organizations", policyOf(statement("Allow", "organizations:*", "*")));
        String effective = naming("TargetId", member, ",\"PolicyType\":\"TAG_POLICY\"");
        String listing = naming("ParentId", own, "");
        String admin = naming("AccountId", member, ",\"ServicePrincipal\":\"config.amazonaws.com\"");

        // No tag policy applies to the account, which Organizations says of a request it runs.
        call(reader, "DescribeEffectivePolicy", effective).statusCode(400)
                .body("__type", containsString("EffectivePolicyNotFoundException"));
        refused(reader, "DescribeEffectivePolicy", MANAGEMENT,
                naming("TargetId", MANAGEMENT, ",\"PolicyType\":\"TAG_POLICY\""));
        refused(reader, "ListAccountsForParent", own, listing);

        call(MANAGEMENT, "EnableAWSServiceAccess", naming("ServicePrincipal", "config.amazonaws.com", ""))
                .statusCode(200);
        call(MANAGEMENT, "RegisterDelegatedAdministrator", admin).statusCode(200);
        call(reader, "ListAccountsForParent", listing).statusCode(200);
        call(reader, "ListParents", naming("ChildId", member, "")).statusCode(200);
        call(reader, "ListTagsForResource", naming("ResourceId", own, "")).statusCode(200);
        call(reader, "DescribeOrganizationalUnit", naming("OrganizationalUnitId", own, "")).statusCode(200);
        refused(reader, "TagResource", own, naming("ResourceId", own, TAGS));

        // Its own policies decide a read, and a Deny in the organization's resource policy still refuses it.
        call(MANAGEMENT, "PutResourcePolicy", """
                {"Content":"{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Effect\\":\\"Deny\\",\\"Principal\\":\
                {\\"AWS\\":\\"%s\\"},\\"Action\\":\\"organizations:ListAccountsForParent\\",\\"Resource\\":\\"*\\"}]}"}\
                """.formatted(member)).statusCode(200);
        refused(reader, "ListAccountsForParent", own, listing);
        call(reader, "ListOrganizationalUnitsForParent", listing).statusCode(200);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(member, "iam"), user,
                "organizations", policyOf(statement("Allow", "organizations:*", arn("ou", other))));
        refused(reader, "ListOrganizationalUnitsForParent", own, listing);

        call(MANAGEMENT, "DeregisterDelegatedAdministrator", admin).statusCode(200);
        refused(reader, "ListOrganizationalUnitsForParent", other, naming("ParentId", other, ""));
    }

    private String arn(String type, String id) {
        return arns.formatted(type) + id;
    }

    private static String attaching(String policy, String target) {
        return naming("PolicyId", policy, ",\"TargetId\":\"" + target + "\"");
    }

    private String moving(String source, String destination) {
        return naming("AccountId", member, ",\"SourceParentId\":\"" + source + "\",\"DestinationParentId\":\""
                + destination + "\"");
    }

    private static String naming(String field, String id, String more) {
        return "{\"" + field + "\":\"" + id + "\"" + more + "}";
    }

    private void refused(String operation, String id, String body) {
        refused(caller, operation, id, body);
    }

    private void refused(String principal, String operation, String id, String body) {
        call(principal, operation, body).statusCode(400).body("__type", containsString("AccessDeniedException"))
                .body("message", containsString("/" + id));
    }

    private ValidatableResponse call(String principal, String operation, String body) {
        return organizations.request(principal, operation, body).port(endpoint.getPort()).post("/").then();
    }

    private void allow(String... resources) {
        policy(String.join(",", List.of(resources).stream()
                .map(resource -> statement("Allow", "organizations:*", resource)).toList()));
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam(), user, "organizations", policyOf(statements));
    }

    private static String iam() {
        return EnforcementFixtures.auth(MANAGEMENT, "iam");
    }
}
