package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.UniqueNames;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.EntityType;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.iam.model.RoleDetail;
import software.amazon.awssdk.services.iam.model.RoleLastUsed;
import software.amazon.awssdk.services.iam.model.User;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises trust-principal identity through signed public IAM and STS requests. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
@Timeout(90)
class IamTrustPrincipalBindingSdkTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String ROOT_ARN = "arn:aws:iam::" + ACCOUNT + ":root";
    private static final AwsCredentials ROOT = AwsBasicCredentials.create("test", "test");
    private static final String ASSUME_POLICY = IamTestPolicies.allow("\"sts:AssumeRole\"", "*");

    @TestHTTPResource("/")
    URI endpoint;

    private final String marker = "trust-" + UniqueNames.Hex8.suffix();
    /** Every role and user of a test is under this path. */
    private final String path = "/" + marker + "/";
    private IamClient admin;

    /** A role or a user that may assume roles. */
    private record Principal(String kind, String label, String id, String arn) {}

    @BeforeEach
    void openAdmin() {
        admin = iam(Region.US_EAST_1);
    }

    @AfterEach
    void deleteRolesAndUsers() {
        admin.listRoles(b -> b.pathPrefix(path)).roles().forEach(role -> deleteRole(role.roleName()));
        admin.listUsers(b -> b.pathPrefix(path)).users().forEach(user -> deleteUser(user.userName()));
        admin.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "user"})
    void missingPrincipalCannotCreateARole(String kind) {
        assertCreateRefused(admin, "target", trust(arn(kind, "missing")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "user"})
    void rejectedArrayUpdatePreservesTheEntireHeldRole(String kind) {
        Role source = createRole("source", trust(ROOT_ARN));
        createRole("target", trust(ROOT_ARN));
        allowAssume("target");
        assertUpdateRefused("target", trust(source.arn(), arn(kind, "missing")));
        assertEquals(json(ASSUME_POLICY), json(admin.getRolePolicy(b ->
                b.roleName(name("target")).policyName("assume")).policyDocument()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "user"})
    void liveIdsAreAcceptedAndDeletedIdsCannotBeSavedAgain(String kind) {
        Principal source = create(kind, "source");
        assertEquals(arn(kind, "source"), source.arn());
        Role target = createRole(admin, "target", trust(source.id()), trust(source.arn()));
        assertEquals(Set.of(source.arn()), principals("target"));
        update("target", trust(ROOT_ARN));
        update("target", trust(source.id()));
        assertEquals(Set.of(source.arn()), principals("target"));
        assume(credentials(source), target.arn());

        delete(source);
        assertEquals(Set.of(source.id()), principals("target"));
        assertUpdateRefused("target", trust(source.id()));
        assertCreateRefused(admin, "refused", trust(source.id()));

        Principal replacement = create(kind, "source");
        assertNotEquals(source.id(), replacement.id());
        assertEquals(source.arn(), replacement.arn());
        AwsCredentials newCaller = credentials(replacement);
        assertDenied(newCaller, target.arn());
        assertUpdateRefused("target", trust(source.id()));
        update("target", trust(replacement.id()));
        assertEquals(Set.of(source.arn()), principals("target"));
        assume(newCaller, target.arn());
    }

    @Test
    void targetIdentityErrorsPrecedePrincipalAdmission() {
        createRole("target", trust(ROOT_ARN));
        Role before = role("target");
        String missingPrincipal = trust(arn("role", "missing-principal"));
        AwsSdkErrors.assertAwsError("EntityAlreadyExists", 409, () -> createRole("target", missingPrincipal));
        assertRoleState(before, role("target"));
        AwsSdkErrors.assertAwsError("NoSuchEntity", 404, () -> update("missing-target", missingPrincipal));
        assertNoRole("missing-target");
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "user"})
    void principalLookupRequiresItsActualPath(String kind) {
        String wrong = create(kind, "source").arn().replace(path, "/wrong-path/");
        assertTrue(wrong.contains("/wrong-path/"));
        assertCreateRefused(admin, "target", trust(wrong));
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "user"})
    void partitionBoundariesApplyToArnsAndExplicitIds(String kind) {
        Principal source = create(kind, "source");
        String wrong = source.arn().replace("arn:aws:", "arn:aws-cn:");
        assertCreateRefused(admin, "refused", trust(wrong));
        createRole("target", trust(ROOT_ARN));
        assertUpdateRefused("target", trust(wrong));
        try (IamClient china = iam(Region.CN_NORTH_1)) {
            assertCreateRefused(china, "other-refused", trust(source.id()));
            String chinaTrust = trust(ROOT_ARN.replace("arn:aws:", "arn:aws-cn:"));
            Role other = createRole(china, "other", chinaTrust, chinaTrust);
            assertEquals(arn("role", "other").replace("arn:aws:", "arn:aws-cn:"), other.arn());
            assertUpdateRefused("other", trust(source.id()));
            assertUpdateRefused("other", trust(source.arn()));
            assertUpdateRefused("target", trust(other.roleId()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "user"})
    void aRecreatedPrincipalNeedsAnExplicitTrustSaveBeforeItCanAssume(String kind) {
        Principal source = create(kind, "source");
        Role target = createRole("target", trust(source.arn()));
        assertEquals(Set.of(source.arn()), principals("target"));
        assume(credentials(source), target.arn());

        delete(source);
        assertEquals(Set.of(source.id()), principals("target"));
        Principal recreated = create(kind, "source");
        assertEquals(source.arn(), recreated.arn());
        assertNotEquals(source.id(), recreated.id());
        AwsCredentials newCaller = credentials(recreated);
        assertEquals(Set.of(source.id()), principals("target"));
        assertDenied(newCaller, target.arn());

        update("target", trust(recreated.arn()));
        assertEquals(Set.of(recreated.arn()), principals("target"));
        assume(newCaller, target.arn());
    }

    @Test
    void principalArnConditionContinuesMatchingTheRecreatedRole() {
        Principal source = create("role", "source");
        ObjectNode policy = (ObjectNode) json(trust(ROOT_ARN));
        ((ObjectNode) policy.path("Statement").get(0)).putObject("Condition")
                .putObject("ArnEquals").put("aws:PrincipalArn", source.arn());
        Role target = createRole("target", policy.toString());
        assume(credentials(source), target.arn());
        delete(source);
        Principal recreated = create("role", "source");
        assertNotEquals(source.id(), recreated.id());
        assertEquals(policy, json(role("target").assumeRolePolicyDocument()));
        assume(credentials(recreated), target.arn());
    }

    @Test
    void renamedUserKeepsItsIdentityAndDisplaysItsCurrentArn() {
        Principal source = create("user", "source");
        AwsCredentials caller = credentials(source);
        Role target = createRole("target", trust(source.arn()));
        assume(caller, target.arn());
        admin.updateUser(b -> b.userName(name("source")).newUserName(name("renamed")));
        User current = admin.getUser(b -> b.userName(name("renamed"))).user();
        assertEquals(source.id(), current.userId());
        assertNotEquals(source.arn(), current.arn());
        AwsSdkErrors.assertAwsError("NoSuchEntity", 404, () -> admin.getUser(b -> b.userName(name("source"))));
        assertEquals(Set.of(current.arn()), principals("target"));
        assume(caller, target.arn());
    }

    @Test
    void listAndAuthorizationDetailsResolveLiveAndDeletedIdsAcrossRegions() {
        Principal role = create("role", "source");
        Principal user = create("user", "user");
        createRole("target", trust(role.arn(), user.arn()));
        assertProjections(Set.of(role.arn(), user.arn()));
        delete(role);
        delete(user);
        assertProjections(Set.of(role.id(), user.id()));
        assertNotEquals(role.id(), create("role", "source").id());
        assertNotEquals(user.id(), create("user", "user").id());
        assertProjections(Set.of(role.id(), user.id()));
    }

    @Test
    void bindingLeavesConditionsAccountsServicesAndOtherStatementFieldsIntact() {
        Principal source = create("role", "source");
        Principal user = create("user", "user");
        ObjectNode document = (ObjectNode) json(trust(source.arn(), user.arn(), ROOT_ARN));
        ObjectNode statement = (ObjectNode) document.path("Statement").get(0);
        statement.put("Sid", "PreservedStatement");
        ObjectNode principal = (ObjectNode) statement.path("Principal");
        principal.put("Service", "lambda.amazonaws.com");
        statement.putObject("Condition").putObject("ArnEquals").put("aws:PrincipalArn", source.arn());
        createRole("target", document.toString());
        assertEquals(normalizedPrincipalOrder(document.toString()),
                normalizedPrincipalOrder(role("target").assumeRolePolicyDocument()));
        delete(source);
        delete(user);
        principal.putArray("AWS").add(source.id()).add(user.id()).add(ROOT_ARN);
        assertEquals(normalizedPrincipalOrder(document.toString()),
                normalizedPrincipalOrder(role("target").assumeRolePolicyDocument()));
    }

    @Test
    void cloudFormationCreatesTheReferencedRoleBeforeSavingItsTrust() {
        ObjectNode targetTrust = (ObjectNode) json(trust(ROOT_ARN));
        ((ObjectNode) targetTrust.path("Statement").get(0).path("Principal")).putObject("AWS")
                .putArray("Fn::GetAtt").add("Source").add("Arn");
        String source = """
                "Source":{"Type":"AWS::IAM::Role","Properties":{"RoleName":"%s","Path":"%s",
                 "AssumeRolePolicyDocument":%s,"Policies":[{"PolicyName":"assume","PolicyDocument":%s}]}},
                """.formatted(name("source"), path, trust(ROOT_ARN), ASSUME_POLICY);
        withStack(source, targetTrust.toString(), "CREATE_COMPLETE", (cfn, events) -> {
            Role actualSource = role("source");
            Role actualTarget = role("target");
            assertEquals(Set.of(actualSource.arn()), principals("target"));
            for (String logical : List.of("Source", "Target")) {
                String name = "Source".equals(logical) ? actualSource.roleName() : actualTarget.roleName();
                assertEquals(name, cfn.describeStackResource(b -> b.stackName(marker).logicalResourceId(logical))
                        .stackResourceDetail().physicalResourceId());
                assertTrue(events.stream().anyMatch(event -> logical.equals(event.logicalResourceId())
                        && name.equals(event.physicalResourceId()) && "AWS::IAM::Role".equals(event.resourceType())
                        && "CREATE_COMPLETE".equals(event.resourceStatusAsString())));
            }
            assume(assume(ROOT, actualSource.arn()), actualTarget.arn());
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"role", "user"})
    void cloudFormationRejectsAnUncreatedPrincipalAndRollsBack(String kind) {
        String missing = arn(kind, "missing");
        withStack("", trust(missing), "ROLLBACK_COMPLETE", (cfn, events) -> {
            assertTrue(events.stream().anyMatch(event -> "Target".equals(event.logicalResourceId())
                    && "AWS::IAM::Role".equals(event.resourceType())
                    && "CREATE_FAILED".equals(event.resourceStatusAsString())
                    && event.resourceStatusReason() != null
                    && event.resourceStatusReason().contains("Invalid principal in policy")
                    && event.resourceStatusReason().contains(missing)), events.toString());
            assertNoRole("target");
        });
    }

    private interface StackCheck {
        void check(CloudFormationClient cfn, List<StackEvent> events);
    }

    /** A stack of {@code before} and a role Target that trusts {@code trust}, checked once it is {@code expected}. */
    private void withStack(String before, String trust, String expected, StackCheck check) {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ROOT,
                Region.US_EAST_1, endpoint)) {
            cfn.createStack(b -> b.stackName(marker).capabilities(Capability.CAPABILITY_NAMED_IAM).templateBody("""
                    {"Resources":{%s"Target":{"Type":"AWS::IAM::Role","Properties":{"RoleName":"%s","Path":"%s",
                     "AssumeRolePolicyDocument":%s}}}}
                    """.formatted(before, name("target"), path, trust)));
            try {
                CfnStackWaits.awaitStatus(cfn, marker, expected);
                check.check(cfn, cfn.describeStackEvents(b -> b.stackName(marker)).stackEvents());
            } finally {
                CfnStackWaits.deleteStack(cfn, marker);
            }
        }
    }

    private String name(String label) {
        return marker + "-" + label;
    }

    private String arn(String kind, String label) {
        return "arn:aws:iam::" + ACCOUNT + ":" + kind + path + name(label);
    }

    private IamClient iam(Region region) {
        return AwsTestClients.create(IamClient.builder(), ROOT, region, endpoint);
    }

    private Role createRole(String label, String trust) {
        return createRole(admin, label, trust, trust);
    }

    /** A role made with {@code trust}, which its reads answer as {@code readBack}. */
    private Role createRole(IamClient client, String label, String trust, String readBack) {
        Role created = client.createRole(b -> b.roleName(name(label)).path(path).description("trusts a principal")
                .tags(tag -> tag.key("owner").value(marker)).assumeRolePolicyDocument(trust)).role();
        assertEquals(json(trust), json(created.assumeRolePolicyDocument()));
        assertNull(created.roleLastUsed());
        assertRoleState(created.toBuilder().assumeRolePolicyDocument(readBack)
                .roleLastUsed(RoleLastUsed.builder().build()).build(), role(label));
        return created;
    }

    private Role role(String label) {
        return admin.getRole(b -> b.roleName(name(label))).role();
    }

    private void update(String label, String trust) {
        admin.updateAssumeRolePolicy(b -> b.roleName(name(label)).policyDocument(trust));
    }

    private void allowAssume(String label) {
        admin.putRolePolicy(b -> b.roleName(name(label)).policyName("assume").policyDocument(ASSUME_POLICY));
    }

    private Principal create(String kind, String label) {
        if ("role".equals(kind)) {
            Role role = createRole(label, trust(ROOT_ARN));
            allowAssume(label);
            return new Principal(kind, label, role.roleId(), role.arn());
        }
        User user = admin.createUser(b -> b.userName(name(label)).path(path)).user();
        assertEquals(user, admin.getUser(b -> b.userName(name(label))).user());
        admin.putUserPolicy(b -> b.userName(name(label)).policyName("assume").policyDocument(ASSUME_POLICY));
        return new Principal(kind, label, user.userId(), user.arn());
    }

    /** A session of the role or an access key of the user. */
    private AwsCredentials credentials(Principal principal) {
        if ("role".equals(principal.kind())) {
            return assume(ROOT, principal.arn());
        }
        AccessKey key = admin.createAccessKey(b -> b.userName(name(principal.label()))).accessKey();
        return AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey());
    }

    private void delete(Principal principal) {
        if ("role".equals(principal.kind())) {
            deleteRole(name(principal.label()));
            assertNoRole(principal.label());
        } else {
            deleteUser(name(principal.label()));
        }
    }

    private void deleteRole(String name) {
        admin.listRolePolicies(b -> b.roleName(name)).policyNames()
                .forEach(policy -> admin.deleteRolePolicy(b -> b.roleName(name).policyName(policy)));
        admin.deleteRole(b -> b.roleName(name));
    }

    private void deleteUser(String name) {
        admin.listAccessKeys(b -> b.userName(name)).accessKeyMetadata()
                .forEach(key -> admin.deleteAccessKey(b -> b.userName(name).accessKeyId(key.accessKeyId())));
        admin.listUserPolicies(b -> b.userName(name)).policyNames()
                .forEach(policy -> admin.deleteUserPolicy(b -> b.userName(name).policyName(policy)));
        admin.deleteUser(b -> b.userName(name));
    }

    private AwsCredentials assume(AwsCredentials caller, String roleArn) {
        try (StsClient client = sts(caller)) {
            Credentials issued = client.assumeRole(b -> b.roleArn(roleArn).roleSessionName("session")).credentials();
            AwsCredentials session = AwsSessionCredentials.create(issued.accessKeyId(), issued.secretAccessKey(),
                    issued.sessionToken());
            try (StsClient assumed = sts(session)) {
                assertEquals(ACCOUNT, assumed.getCallerIdentity().account());
            }
            return session;
        }
    }

    private StsClient sts(AwsCredentials caller) {
        return AwsTestClients.create(StsClient.builder(), caller, Region.US_EAST_1, endpoint);
    }

    private void assertDenied(AwsCredentials caller, String roleArn) {
        AwsSdkErrors.assertAwsError("AccessDenied", 403, () -> assume(caller, roleArn));
    }

    private static void assertMalformed(Executable call) {
        AwsSdkErrors.assertAwsError("MalformedPolicyDocument", 400, call);
    }

    private void assertCreateRefused(IamClient client, String label, String trust) {
        assertMalformed(() -> createRole(client, label, trust, trust));
        assertNoRole(label);
    }

    private void assertUpdateRefused(String label, String trust) {
        Role before = role(label);
        assertMalformed(() -> update(label, trust));
        assertRoleState(before, role(label));
    }

    private void assertNoRole(String label) {
        AwsSdkErrors.assertAwsError("NoSuchEntity", 404, () -> role(label));
    }

    /** GetRole, ListRoles and GetAccountAuthorizationDetails of another Region give {@code expected} for the target. */
    private void assertProjections(Set<String> expected) {
        try (IamClient regional = iam(Region.EU_WEST_1)) {
            String target = name("target");
            assertEquals(expected, principalsOf(regional.getRole(b -> b.roleName(target)).role()
                    .assumeRolePolicyDocument()));
            assertEquals(List.of(expected), regional.listRolesPaginator(b -> b.pathPrefix(path).maxItems(1)).roles()
                    .stream().filter(role -> target.equals(role.roleName()))
                    .map(role -> principalsOf(role.assumeRolePolicyDocument())).toList());
            assertEquals(List.of(expected), regional.getAccountAuthorizationDetailsPaginator(b ->
                    b.filter(EntityType.ROLE).maxItems(1)).stream().flatMap(page -> page.roleDetailList().stream())
                    .filter(role -> target.equals(role.roleName())).map(RoleDetail::assumeRolePolicyDocument)
                    .map(IamTrustPrincipalBindingSdkTest::principalsOf).toList());
        }
    }

    private static String trust(String... principals) {
        ObjectNode document = MAPPER.createObjectNode().put("Version", "2012-10-17");
        ObjectNode principal = document.putArray("Statement").addObject()
                .put("Effect", "Allow").put("Action", "sts:AssumeRole").putObject("Principal");
        if (principals.length == 1) {
            principal.put("AWS", principals[0]);
        } else {
            principal.set("AWS", MAPPER.valueToTree(principals));
        }
        return document.toString();
    }

    private static JsonNode json(String document) {
        return MAPPER.readTree(document.startsWith("%")
                ? URLDecoder.decode(document, StandardCharsets.UTF_8) : document);
    }

    private static void assertRoleState(Role expected, Role actual) {
        assertEquals(normalizedPrincipalOrder(expected.assumeRolePolicyDocument()),
                normalizedPrincipalOrder(actual.assumeRolePolicyDocument()));
        assertEquals(expected.toBuilder().assumeRolePolicyDocument(null).build(),
                actual.toBuilder().assumeRolePolicyDocument(null).build());
    }

    private static JsonNode normalizedPrincipalOrder(String document) {
        JsonNode root = json(document);
        for (JsonNode statement : root.path("Statement")) {
            if (statement.path("Principal").path("AWS") instanceof ArrayNode array) {
                List<JsonNode> values = new ArrayList<>();
                array.forEach(values::add);
                values.sort(Comparator.comparing(JsonNode::toString));
                array.removeAll().addAll(values);
            }
        }
        return root;
    }

    private Set<String> principals(String label) {
        return principalsOf(role(label).assumeRolePolicyDocument());
    }

    private static Set<String> principalsOf(String document) {
        JsonNode aws = json(document).path("Statement").get(0).path("Principal").path("AWS");
        if (!aws.isArray()) {
            return Set.of(aws.asString());
        }
        Set<String> values = new LinkedHashSet<>();
        aws.forEach(value -> values.add(value.asString()));
        return values;
    }
}
