package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ServicePrincipalMembershipsTest {

    private static final String ACCOUNT = "246813579012";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/workloads/worker";
    private static final String SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/worker/i-123";
    private static final String SERVICE = "example.aws.internal";
    private static final String ALLOW = """
            {"Statement":{"Effect":"Allow","Action":"execute-api:Invoke","Resource":"*"}}
            """;
    private static final String DENY = ALLOW.replace("\"Allow\"", "\"Deny\"");
    private static final String FIXTURE = """
            {"arn:aws:iam::246813579012:root":["example.aws.internal","example.amazonaws.com",
              "feature_with_underscore.example.internal"],
             "arn:aws:iam::246813579014:root":["example.aws.internal"],
             "arn:aws-cn:iam::246813579012:root":["china.example.aws.internal"]}
            """;
    private static final String KEYED = "credentials.example.com";
    private static final String KEYED_FIXTURE = """
            {"arn:aws:iam::246813579012:root":["example.aws.internal",
              {"name":"credentials.example.com","context":{"credentials.example.com:region":["eu-west-1"],
                "credentials.example.com:hostclass":["FLEET-A","FLEET-B"]}}],
             "arn:aws:iam::246813579014:root":["credentials.example.com"]}
            """;

    /** Memberships narrowed to the account's root alone, and to a role other than the one asked about. */
    private static final String NARROWED = """
            {"arn:aws:iam::246813579012:root":[
              {"name":"example.aws.internal","callers":["arn:aws:iam::246813579012:root"]},
              {"name":"credentials.example.com","callers":["arn:aws:iam::246813579012:root"],
               "context":{"credentials.example.com:region":["eu-west-1"]}},
              {"name":"example.amazonaws.com","roles":["arn:aws:iam::246813579012:role/other"]}]}
            """;

    @TempDir
    Path directory;

    private ServicePrincipalMemberships load(String json) throws Exception {
        return new ServicePrincipalMemberships(Files.writeString(directory.resolve("memberships.json"), json));
    }

    @Test
    void membershipsAreManyToManyAndScopedToTheCurrentAccountAndPartition() throws Exception {
        ServicePrincipalMemberships memberships = load(FIXTURE);
        assertTrue(memberships.contains(SESSION, SERVICE));
        assertTrue(memberships.contains(ROLE, "example.amazonaws.com"));
        assertTrue(memberships.contains(ROLE, "feature_with_underscore.example.internal"));
        assertTrue(memberships.contains("arn:aws:iam::246813579014:user/worker", SERVICE));
        assertFalse(memberships.contains("arn:aws:iam::135792468013:role/customer-role", SERVICE));
        assertFalse(memberships.contains("arn:aws-cn:sts::" + ACCOUNT + ":assumed-role/worker/s", SERVICE));
        assertTrue(memberships.contains("arn:aws-cn:sts::" + ACCOUNT + ":assumed-role/worker/s",
                "china.example.aws.internal"));
        assertFalse(memberships.contains(null, SERVICE));
        assertFalse(memberships.contains("arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-123", SERVICE));
    }

    @Test
    void membershipNamesAreExactWithNoWildcardOrRegionalFolding() throws Exception {
        ServicePrincipalMemberships memberships = load(FIXTURE);
        for (String name : List.of("*", "*.aws.internal", "Example.aws.internal", "example.eu-west-1.amazonaws.com",
                "example.amazonaws.com.cn", "other.aws.internal")) {
            assertFalse(memberships.contains(SESSION, name), name);
        }
    }

    @Test
    void defaultConfigurationDoesNotCreateMemberships() {
        assertFalse(new ServicePrincipalMemberships().contains(SESSION, SERVICE));
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecision(evaluator, "Allow"));
        assertEquals(Decision.ALLOW, evaluator.evaluateServicePrincipal(
                List.of(policy("Allow")), SERVICE, "execute-api:Invoke", "*", Map.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "null", "[]", "{} {}", "{\"arn:aws:iam::246813579012:root\":null}",
            "{\"246813579012\":[]}", "{\"arn:aws:iam::246813579012:user/worker\":[]}",
            "{\"arn:aws:iam:us-east-1:246813579012:root\":[]}", "{\"arn:unknown:iam::246813579012:root\":[]}",
            "{\"arn:aws:iam::123:root\":[]}", "{\"arn:AWS:iam::246813579012:root\":[]}",
            "{\"arn:aws:iam::246813579012:root\":[1]}", "{\"arn:aws:iam::246813579012:root\":[\"*\"]}",
            "{\"arn:aws:iam::246813579012:root\":[\"example.aws.internal\",\"example.aws.internal\"]}",
            "{\"arn:aws:iam::246813579012:root\":[\" example.aws.internal\"]}",
            "{\"arn:aws:iam::246813579012:root\":[],\"arn:aws:iam::246813579012:root\":[\"other.aws.internal\"]}",
            "{\"arn:aws:iam::246813579012:root\":[{}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\"}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"context\":{\"a.example:key\":[\"v\"]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"callers\":[]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"callers\":[\"*\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"callers\":[\"arn:aws:iam::246813579014:root\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"callers\":[\"arn:aws:s3::246813579012:x\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"callers\":[\"arn:aws:iam::246813579012:root\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":\"arn:aws:iam::246813579012:role/r\"}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[1]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[\"*\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[\"arn:aws:iam::*:role/r\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[\"arn:aws:iam::246813579012:user/u\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[\"arn:other:iam::246813579012:role/r\"]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[\"arn:aws:iam::246813579012:role/r\"],\"context\":{}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"roles\":[\"arn:aws:iam::246813579012:role/r\"],\"x\":1}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":[]}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"a.example:key\":[\"v\"]},\"x\":1}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"aws:SourceArn\":[\"v\"]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"b.example:key\":[\"v\"]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"a.example:\":[\"v\"]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"a.example:a key\":[\"v\"]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"a.example:key\":\"v\"}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"a.example:key\":[]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"a.example\",\"context\":{\"a.example:key\":[1]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[{\"name\":\"aws\",\"context\":{\"aws:SourceArn\":[\"v\"]}}]}",
            "{\"arn:aws:iam::246813579012:root\":[\"a.example\",{\"name\":\"a.example\",\"context\":{\"a.example:key\":[\"v\"]}}]}"
    })
    void malformedFixtureIsRejectedInsteadOfGrantingPartialMemberships(String json) {
        assertThrows(IllegalArgumentException.class, () -> load(json));
    }

    @Test
    void oversizedAndMissingFilesAreRejectedAndLoadedMembershipsAreImmutable() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new ServicePrincipalMemberships(directory.resolve("missing")));
        assertThrows(IllegalArgumentException.class,
                () -> load(" ".repeat(ServicePrincipalMemberships.MAX_FILE_BYTES + 1)));
        ServicePrincipalMemberships memberships = load(FIXTURE);
        load("{}");
        assertTrue(memberships.contains(SESSION, SERVICE), "The fixture is a startup snapshot");
    }

    @Test
    void membershipDoesNotBypassIdentitySessionBoundaryOrScpPolicies() throws Exception {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper(), load(FIXTURE));
        ResourcePolicyDecision resource = resourceDecision(evaluator, "Allow");
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, resource);
        for (ResourceAccountRelationship relationship : ResourceAccountRelationship.values()) {
            assertEquals(Decision.ALLOW, decide(evaluator, CallerContext.of(List.of(ALLOW)), resource, relationship));
            for (CallerContext restricted : List.of(
                    CallerContext.of(List.of()),
                    CallerContext.of(List.of(ALLOW, DENY)),
                    new CallerContext(List.of(ALLOW), "{\"Statement\":[]}", null),
                    new CallerContext(List.of(ALLOW), DENY, null),
                    new CallerContext(List.of(ALLOW), null, "{\"Statement\":[]}"),
                    new CallerContext(List.of(ALLOW), null, DENY),
                    CallerContext.of(List.of(ALLOW)).withScpLevels(List.of(List.of(DENY))))) {
                assertEquals(Decision.DENY, decide(evaluator, restricted, resource, relationship));
            }
        }
        ResourcePolicyDecision denied = resourceDecision(evaluator, "Deny");
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, denied);
        assertEquals(Decision.DENY, decide(evaluator, CallerContext.of(List.of(ALLOW)), denied,
                ResourceAccountRelationship.CROSS_ACCOUNT));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicyFor(
                List.of(policy("Allow")), RequestPrincipal.anonymous(), "execute-api:Invoke", "*", Map.of()));
    }

    @Test
    void trustPoliciesMatchMembershipWithoutHidingCallerConditionsOrExplicitDenies() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AssumeRolePolicyEvaluator evaluator =
                new AssumeRolePolicyEvaluator(mapper, new IamPolicyEvaluator(mapper, load(FIXTURE)));
        IamService.CallerArns caller = new IamService.CallerArns(SESSION, ROLE);
        String trust = """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"Service":["other.aws.internal","example.aws.internal"]},
                "Condition":{"ArnEquals":{"aws:PrincipalArn":"%s"}}}}
                """.formatted(ROLE);
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.ALLOW_ACCOUNT,
                evaluator.decide(trust, caller, ACCOUNT, Map.of()));
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                evaluator.decide(trust.replace("\"Allow\"", "\"Deny\""), caller, ACCOUNT, Map.of()));
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.NEUTRAL,
                evaluator.decide(trust.replace(ROLE, ROLE + "-other"), caller, ACCOUNT, Map.of()));
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.NEUTRAL,
                evaluator.decide(trust, new IamService.CallerArns(
                        "arn:aws:sts::135792468013:assumed-role/customer/s",
                        "arn:aws:iam::135792468013:role/customer"), "135792468013", Map.of()));
    }

    @Test
    void aMembershipBringsTheConditionKeysOfItsOwnServicePrincipalAlone() throws Exception {
        ServicePrincipalMemberships memberships = load(KEYED_FIXTURE);
        assertTrue(memberships.contains(SESSION, KEYED));
        assertEquals(Map.of(KEYED + ":region", List.of("eu-west-1"), KEYED + ":hostclass", List.of("FLEET-A", "FLEET-B")),
                memberships.conditionKeys(SESSION, KEYED, null));
        assertEquals(Map.of(), memberships.conditionKeys(SESSION, SERVICE, null));
        assertEquals(Map.of(), memberships.conditionKeys(SESSION, null, null));
        assertEquals(Map.of(), memberships.conditionKeys("arn:aws:iam::246813579014:role/worker", KEYED, null));
        assertEquals(Map.of(), memberships.conditionKeys("arn:aws:iam::135792468013:role/worker", KEYED, null));
    }

    /**
     * A trust that names the service under a condition on the service's own keys holds for a member that brings them,
     * and only where the statement names the service: the caller's own request carries no such key.
     */
    @Test
    void trustConditionsOnTheServicesOwnKeysHoldForAMemberThatBringsThem() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AssumeRolePolicyEvaluator evaluator =
                new AssumeRolePolicyEvaluator(mapper, new IamPolicyEvaluator(mapper, load(KEYED_FIXTURE)));
        IamService.CallerArns caller = new IamService.CallerArns(SESSION, ROLE);
        String trust = """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":["sts:AssumeRole","sts:TagSession"],
                "Principal":{"Service":["ec2.amazonaws.com","credentials.example.com"]},
                "Condition":{"ForAnyValue:StringLike":{"credentials.example.com:region":["eu-west-1"],
                  "credentials.example.com:hostclass":["FLEET-B","FLEET-C*"]}}}}
                """;
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.ALLOW_ACCOUNT, evaluator.decide(trust, caller, ACCOUNT, Map.of()));
        assertTrue(evaluator.allowsCompanion("sts:TagSession", trust, caller, ACCOUNT, Map.of()));
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                evaluator.decide(trust.replace("\"Allow\"", "\"Deny\""), caller, ACCOUNT, Map.of()));
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.NEUTRAL,
                evaluator.decide(trust.replace("eu-west-1", "us-east-1"), caller, ACCOUNT, Map.of()));

        // The key is there, so a condition that wants another value does not hold.
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.NEUTRAL, evaluator.decide(
                trust.replace("ForAnyValue:StringLike", "StringNotLike"), caller, ACCOUNT, Map.of()));

        IamService.CallerArns withoutKeys = new IamService.CallerArns("arn:aws:sts::246813579014:assumed-role/worker/s",
                "arn:aws:iam::246813579014:role/worker");
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.NEUTRAL,
                evaluator.decide(trust, withoutKeys, "246813579014", Map.of()));

        String account = "\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"";
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.NEUTRAL, evaluator.decide(trust.replace(
                "\"Service\":[\"ec2.amazonaws.com\",\"credentials.example.com\"]", account), caller, ACCOUNT, Map.of()));
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.ALLOW_ACCOUNT, evaluator.decide(trust.replace(
                "\"Service\":", account + ",\"Service\":"), caller, ACCOUNT, Map.of()));
        // Beside a principal of its own, a statement that needs no such key still names the caller itself.
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.ALLOW, evaluator.decide("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"AWS":"%s","Service":"credentials.example.com"}}}
                """.formatted(ROLE), caller, ACCOUNT, Map.of()));
    }

    /**
     * A membership for named roles counts in the trust of those alone: for no other role, for no other resource, and not
     * where the policy's role is not known. Read as a trust and as a resource policy, which enforcement does with it.
     */
    @Test
    void aMembershipForNamedRolesCountsInTheirTrustAlone() throws Exception {
        String named = "arn:aws:iam::135792468013:role/service/hosts/InstanceRole-ABC";
        ServicePrincipalMemberships memberships = load("""
                {"arn:aws:iam::246813579012:root":[{"name":"example.aws.internal","roles":[
                  "arn:aws:iam::135792468013:role/service/hosts/InstanceRole-*","arn:aws:iam::135792468013:role/exact"]},
                  {"name":"credentials.example.com","context":{"credentials.example.com:region":["eu-west-1"]},
                   "roles":["arn:aws:iam::135792468013:role/exact"]}]}
                """);
        for (String role : List.of(named, "arn:aws:iam::135792468013:role/exact")) {
            assertTrue(memberships.contains(SESSION, SERVICE, role), role);
        }
        for (String other : List.of("arn:aws:iam::135792468013:role/service/hosts/Admin", "arn:aws:iam::135792468013:role/exactly",
                "arn:aws:iam::135792468014:role/exact", "arn:aws:iam::135792468013:role/EXACT", "arn:aws:s3:::bucket", "*")) {
            assertFalse(memberships.contains(SESSION, SERVICE, other), other);
        }
        assertFalse(memberships.contains(SESSION, SERVICE));
        assertFalse(memberships.contains("arn:aws:iam::246813579014:role/worker", SERVICE, named));
        assertEquals(List.of("eu-west-1"), memberships.conditionKeys(SESSION, KEYED, "arn:aws:iam::135792468013:role/exact")
                .get(KEYED + ":region"));
        assertEquals(Map.of(), memberships.conditionKeys(SESSION, KEYED, named));

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator policies = new IamPolicyEvaluator(mapper, memberships);
        AssumeRolePolicyEvaluator trusts = new AssumeRolePolicyEvaluator(mapper, policies);
        IamService.CallerArns caller = new IamService.CallerArns(SESSION, ROLE);
        String trust = """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"Service":"example.aws.internal"}}}
                """;
        IamRole member = role(named, trust);
        IamRole stranger = role("arn:aws:iam::135792468013:role/service/hosts/Admin", trust);
        assertTrue(trusts.allows(member, caller, ACCOUNT, Map.of()));
        assertFalse(trusts.allows(stranger, caller, ACCOUNT, Map.of()));
        assertFalse(trusts.allows(trust, caller, ACCOUNT, Map.of()), "the role is not known");
        String deny = trust.replace("\"Allow\"", "\"Deny\"");
        assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                trusts.decide(role(named, deny), caller, ACCOUNT, Map.of(), "sts:AssumeRole"));
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, trustDecisionOn(policies, trust, member.getArn()));
        assertEquals(ResourcePolicyDecision.NEUTRAL, trustDecisionOn(policies, trust, stranger.getArn()));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, trustDecisionOn(policies, deny, member.getArn()));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecisionOn(policies, """
                {"Statement":{"Effect":"Allow","Principal":{"Service":"example.aws.internal"},"Action":"execute-api:Invoke",
                "Resource":"*"}}
                """));
    }

    /** A membership for named callers: the account's own key alone, or the sessions of one of its roles alone. */
    @Test
    void aMembershipForNamedCallersCountsForThemAlone() throws Exception {
        String root = "arn:aws:iam::246813579012:root";
        String role = "arn:aws:iam::135792468013:role/exact";
        ServicePrincipalMemberships memberships = load("""
                {"arn:aws:iam::246813579012:root":[
                  {"name":"example.aws.internal","callers":["arn:aws:iam::246813579012:root"]},
                  {"name":"example.amazonaws.com","callers":["arn:aws:sts::246813579012:assumed-role/worker/*"],
                   "roles":["arn:aws:iam::135792468013:role/exact"]}]}
                """);
        assertTrue(memberships.contains(root, SERVICE));
        assertTrue(memberships.contains(root, SERVICE, role));
        assertFalse(memberships.contains(SESSION, SERVICE));
        assertFalse(memberships.contains(ROLE, SERVICE, role));
        assertTrue(memberships.contains(SESSION, "example.amazonaws.com", role));
        assertFalse(memberships.contains(SESSION, "example.amazonaws.com"), "for that role's trust alone");
        assertFalse(memberships.contains(SESSION.replace("/worker/", "/other/"), "example.amazonaws.com", role));
        assertFalse(memberships.contains(root, "example.amazonaws.com", role));
    }

    /**
     * Narrowing limits who a membership gives access: where a match refuses, a Deny naming the service or an Allow
     * with a {@code NotPrincipal} naming it, the membership counts by name for every caller of the account.
     */
    @Test
    void aTrustThatAllowsTheAccountAndDeniesTheServiceRefusesACallerTheMembershipIsNarrowedAwayFrom() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator policies = new IamPolicyEvaluator(mapper, load(NARROWED));
        AssumeRolePolicyEvaluator trusts = new AssumeRolePolicyEvaluator(mapper, policies);
        IamService.CallerArns caller = new IamService.CallerArns(SESSION, ROLE);
        String allowAccount = "{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"}}";
        String target = "arn:aws:iam::135792468013:role/target";
        for (String service : List.of(SERVICE, "example.amazonaws.com")) {
            String denyService = "{\"Effect\":\"Deny\",\"Action\":\"sts:AssumeRole\",\"Principal\":{\"Service\":\""
                    + service + "\"}}";
            String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[" + allowAccount + "," + denyService + "]}";
            IamRole role = role(target, trust);
            assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                    trusts.decideAssumeRole(role, caller, ACCOUNT, Map.of()), service);
            assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                    trusts.decideWithPrincipalId(role, caller, ACCOUNT, Map.of(), role.getRoleId()), service);
            assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                    trusts.decide(role, caller, ACCOUNT, Map.of(), "sts:AssumeRole"), service);
            assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                    trusts.decide(trust, caller, ACCOUNT, Map.of()), "the role is not known: " + service);
            assertFalse(trusts.allows(role, caller, ACCOUNT, Map.of()), service);
            assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, trustDecisionOn(policies, trust, target), service);
            assertEquals(AssumeRolePolicyEvaluator.TrustDecision.ALLOW_ACCOUNT, trusts.decideAssumeRole(
                    role(target, "{\"Statement\":[" + allowAccount + "]}"), caller, ACCOUNT, Map.of()), service);
        }
    }

    @Test
    void aDenyNamingTheServiceHoldsForACallerTheMembershipIsNarrowedAwayFromWithItsKeys() throws Exception {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper(), load(NARROWED));
        RequestPrincipal root = RequestPrincipal.iam("arn:aws:iam::" + ACCOUNT + ":root");
        String bucket = "arn:aws:s3:::bucket/key";
        String deny = """
                {"Statement":{"Effect":"Deny","Principal":{"Service":"example.aws.internal"},
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::bucket/*"}}
                """;
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, onBucket(evaluator, deny, RequestPrincipal.roleSession(SESSION, ROLE), bucket));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, onBucket(evaluator, deny, root, bucket));
        // The same statement as an Allow still gives the session nothing: the membership is for the root alone.
        assertEquals(ResourcePolicyDecision.NEUTRAL, onBucket(evaluator, deny.replace("Deny", "Allow"),
                RequestPrincipal.roleSession(SESSION, ROLE), bucket));
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, onBucket(evaluator, deny.replace("Deny", "Allow"), root, bucket));
        // The membership brings its keys to a Deny as it does to an Allow.
        String keyed = """
                {"Statement":{"Effect":"Deny","Principal":{"Service":"credentials.example.com"},
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::bucket/*",
                "Condition":{"StringEquals":{"credentials.example.com:region":"eu-west-1"}}}}
                """;
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                onBucket(evaluator, keyed, RequestPrincipal.roleSession(SESSION, ROLE), bucket));
        assertEquals(ResourcePolicyDecision.NEUTRAL, onBucket(evaluator, keyed.replace("eu-west-1", "us-east-1"),
                RequestPrincipal.roleSession(SESSION, ROLE), bucket));
    }

    @Test
    void anAllowWithANotPrincipalNamingTheServiceExcludesACallerTheMembershipIsNarrowedAwayFrom() throws Exception {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper(), load(NARROWED));
        RequestPrincipal session = RequestPrincipal.roleSession(SESSION, ROLE);
        RequestPrincipal user = RequestPrincipal.iam("arn:aws:iam::" + ACCOUNT + ":user/team/caller");
        RequestPrincipal stranger = RequestPrincipal.roleSession("arn:aws:sts::135792468013:assumed-role/other/s",
                "arn:aws:iam::135792468013:role/other");
        String bucket = "arn:aws:s3:::bucket/key";
        String allow = """
                {"Statement":{"Effect":"Allow","NotPrincipal":{"Service":"example.aws.internal"},
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::bucket/*"}}
                """;
        assertEquals(ResourcePolicyDecision.NEUTRAL, onBucket(evaluator, allow, session, bucket));
        assertEquals(ResourcePolicyDecision.NEUTRAL, onBucket(evaluator, allow, user, bucket));
        assertEquals(ResourcePolicyDecision.ALLOW, onBucket(evaluator, allow, stranger, bucket));
    }

    @Test
    void aDenyWithANotPrincipalNamingTheServiceSparesOnlyTheCallersTheMembershipIsFor() throws Exception {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper(), load(NARROWED));
        RequestPrincipal root = RequestPrincipal.iam("arn:aws:iam::" + ACCOUNT + ":root");
        RequestPrincipal user = RequestPrincipal.iam("arn:aws:iam::" + ACCOUNT + ":user/team/caller");
        String bucket = "arn:aws:s3:::bucket/key";
        String deny = """
                {"Statement":{"Effect":"Deny","NotPrincipal":{"Service":"example.aws.internal"},
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::bucket/*"}}
                """;
        assertEquals(ResourcePolicyDecision.NEUTRAL, onBucket(evaluator, deny, root, bucket));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, onBucket(evaluator, deny, user, bucket));
    }

    /**
     * A caller the membership names is judged with the keys it brings alone: a Deny that its condition spares with them
     * does not apply. A caller the membership does not name, one it is narrowed away from, is not the service: a Deny
     * names the account's membership by name for it, and counts where its condition holds with the keys or without them.
     */
    @Test
    void aDenyOnAKeyTheMembershipBringsCountsWithoutTheKeyOnlyForACallerTheMembershipDoesNotName() throws Exception {
        String key = "\"credentials.example.com:region\"";
        String deny = """
                {"Statement":{"Effect":"Deny","Principal":{"Service":"credentials.example.com"},
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::bucket/*","Condition":%s}}
                """;
        RequestPrincipal session = RequestPrincipal.roleSession(SESSION, ROLE);
        RequestPrincipal root = RequestPrincipal.iam("arn:aws:iam::" + ACCOUNT + ":root");
        String bucket = "arn:aws:s3:::bucket/key";
        List<String> holdsWithTheKey = List.of("{\"StringEquals\":{" + key + ":\"eu-west-1\"}}",
                "{\"StringNotEquals\":{" + key + ":\"us-east-1\"}}",
                "{\"Null\":{" + key + ":\"false\"}}");
        List<String> holdsWithoutTheKey = List.of("{\"StringNotEquals\":{" + key + ":\"eu-west-1\"}}",
                "{\"StringNotEquals\":{" + key + ":[\"eu-west-1\",\"us-east-1\"]}}",
                "{\"Null\":{" + key + ":\"true\"}}");
        String holdsNeither = "{\"StringEquals\":{" + key + ":\"us-east-1\"}}";
        // KEYED_FIXTURE has no callers, so it names every caller of the account. NARROWED names the root alone.
        IamPolicyEvaluator everyone = new IamPolicyEvaluator(JacksonConfig.jsonMapper(), load(KEYED_FIXTURE));
        IamPolicyEvaluator narrowed = new IamPolicyEvaluator(JacksonConfig.jsonMapper(), load(NARROWED));
        for (IamPolicyEvaluator evaluator : List.of(everyone, narrowed)) {
            for (RequestPrincipal named : evaluator == everyone ? List.of(session, root) : List.of(root)) {
                for (String condition : holdsWithTheKey) {
                    assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                            onBucket(evaluator, deny.formatted(condition), named, bucket), condition);
                }
                for (String condition : holdsWithoutTheKey) {
                    assertEquals(ResourcePolicyDecision.NEUTRAL,
                            onBucket(evaluator, deny.formatted(condition), named, bucket), "named: " + condition);
                }
                assertEquals(ResourcePolicyDecision.NEUTRAL,
                        onBucket(evaluator, deny.formatted(holdsNeither), named, bucket), holdsNeither);
            }
        }
        for (String condition : holdsWithTheKey) {
            assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                    onBucket(narrowed, deny.formatted(condition), session, bucket), condition);
        }
        for (String condition : holdsWithoutTheKey) {
            assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                    onBucket(narrowed, deny.formatted(condition), session, bucket), "not named: " + condition);
        }
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                onBucket(narrowed, deny.formatted(holdsNeither), session, bucket), "holds neither way: " + holdsNeither);
        // An Allow always rests on the keys the service sends: a negated comparison does not grant what they refuse.
        for (IamPolicyEvaluator evaluator : List.of(everyone, narrowed)) {
            for (RequestPrincipal caller : List.of(session, root)) {
                for (String condition : holdsWithoutTheKey) {
                    assertEquals(ResourcePolicyDecision.NEUTRAL, onBucket(evaluator,
                            deny.replace("Deny", "Allow").formatted(condition), caller, bucket), condition);
                }
            }
        }
    }

    @Test
    void aTrustDenyOnAKeyTheMembershipBringsCountsWithoutTheKeyOnlyForACallerTheMembershipDoesNotName() throws Exception {
        String key = "\"credentials.example.com:region\"";
        String trust = """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"sts:AssumeRole","Principal":{"AWS":"arn:aws:iam::246813579012:root"}},
                {"Effect":"Deny","Action":"sts:AssumeRole","Principal":{"Service":"credentials.example.com"},
                 "Condition":%s}]}
                """;
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamService.CallerArns caller = new IamService.CallerArns(SESSION, ROLE);
        List<String> holdsWithoutTheKey = List.of("{\"StringNotEquals\":{" + key + ":\"eu-west-1\"}}",
                "{\"Null\":{" + key + ":\"true\"}}");
        String holdsWithTheKey = "{\"StringEquals\":{" + key + ":\"eu-west-1\"}}";
        String holdsNeither = "{\"StringEquals\":{" + key + ":\"us-east-1\"}}";
        // KEYED_FIXTURE names the caller, NARROWED does not: its keyed membership is for the root alone.
        for (String fixture : List.of(KEYED_FIXTURE, NARROWED)) {
            boolean named = fixture.equals(KEYED_FIXTURE);
            IamPolicyEvaluator policies = new IamPolicyEvaluator(mapper, load(fixture));
            AssumeRolePolicyEvaluator trusts = new AssumeRolePolicyEvaluator(mapper, policies);
            for (String condition : holdsWithoutTheKey) {
                IamRole role = role("arn:aws:iam::135792468013:role/target", trust.formatted(condition));
                assertEquals(named ? AssumeRolePolicyEvaluator.TrustDecision.ALLOW_ACCOUNT
                                : AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                        trusts.decideAssumeRole(role, caller, ACCOUNT, Map.of()), fixture + condition);
                assertEquals(named ? ResourcePolicyDecision.ALLOW_ACCOUNT : ResourcePolicyDecision.EXPLICIT_DENY,
                        trustDecisionOn(policies, trust.formatted(condition), role.getArn()), fixture + condition);
            }
            IamRole withTheKey = role("arn:aws:iam::135792468013:role/target", trust.formatted(holdsWithTheKey));
            assertEquals(AssumeRolePolicyEvaluator.TrustDecision.EXPLICIT_DENY,
                    trusts.decideAssumeRole(withTheKey, caller, ACCOUNT, Map.of()), fixture);
            assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                    trustDecisionOn(policies, trust.formatted(holdsWithTheKey), withTheKey.getArn()), fixture);
            IamRole neither = role("arn:aws:iam::135792468013:role/target", trust.formatted(holdsNeither));
            assertEquals(AssumeRolePolicyEvaluator.TrustDecision.ALLOW_ACCOUNT,
                    trusts.decideAssumeRole(neither, caller, ACCOUNT, Map.of()), "holds neither way: " + fixture);
        }
    }

    private static ResourcePolicyDecision onBucket(IamPolicyEvaluator evaluator, String policy, RequestPrincipal caller,
                                                   String resource) {
        return evaluator.evaluateResourcePolicyFor(List.of(policy), caller, "s3:GetObject", resource, Map.of());
    }

    private static IamRole role(String arn, String trust) {
        return new IamRole("AROAEXAMPLEEXAMPLE123", arn.substring(arn.lastIndexOf('/') + 1), "/", arn, trust);
    }

    /** The trust as enforcement reads it, with its role as the resource ({@link RoleTrustPolicyProvider}). */
    private static ResourcePolicyDecision trustDecisionOn(IamPolicyEvaluator evaluator, String trust, String role) {
        String onRole = trust.replace("\"Action\"", "\"Resource\":\"" + role + "\",\"Action\"");
        return evaluator.evaluateResourcePolicyFor(List.of(onRole), RequestPrincipal.roleSession(SESSION, ROLE),
                "sts:AssumeRole", role, Map.of());
    }

    /** The same for a resource policy, as which IAM enforcement also reads the trust of a role that is assumed. */
    @Test
    void resourcePolicyConditionsOnTheServicesOwnKeysHoldForAMemberThatBringsThem() throws Exception {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper(), load(KEYED_FIXTURE));
        String policy = """
                {"Statement":{"Effect":"Allow","Principal":{"Service":["ec2.amazonaws.com","credentials.example.com"]},
                "Action":"execute-api:Invoke","Resource":"*",
                "Condition":{"StringEquals":{"credentials.example.com:region":"eu-west-1"}}}}
                """;
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, resourceDecisionOn(evaluator, policy));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                resourceDecisionOn(evaluator, policy.replace("\"Allow\"", "\"Deny\"")));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecisionOn(evaluator, policy.replace("eu-west-1", "us-east-1")));
        // The key is there, so a condition that wants another value or none does not hold.
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                resourceDecisionOn(evaluator, policy.replace("StringEquals", "StringNotEquals")));
        String account = "\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"";
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecisionOn(evaluator, policy.replace(
                "\"Service\":[\"ec2.amazonaws.com\",\"credentials.example.com\"]", account)));
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT,
                resourceDecisionOn(evaluator, policy.replace("\"Service\":", account + ",\"Service\":")));
        assertEquals(ResourcePolicyDecision.ALLOW, resourceDecisionOn(evaluator, policy
                .replace("\"Service\":", "\"AWS\":\"" + ROLE + "\",\"Service\":").replace("StringEquals", "StringNotEquals")));
    }

    /** IAM compares the names of condition keys without regard to case, so a Deny on one holds in any spelling. */
    @Test
    void aKeyTheMembershipSpellsWithACapitalIsTheOneAResourcePolicyNames() throws Exception {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper(),
                load(KEYED_FIXTURE.replace(":hostclass", ":HostClass")));
        String policy = """
                {"Statement":{"Effect":"Deny","Principal":{"Service":"credentials.example.com"},
                "Action":"execute-api:Invoke","Resource":"*",
                "Condition":{"ForAnyValue:StringEquals":{"credentials.example.com:hostClass":"FLEET-A"}}}}
                """;
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, resourceDecisionOn(evaluator, policy));
        assertEquals(ResourcePolicyDecision.NEUTRAL, resourceDecisionOn(evaluator, policy.replace("Deny", "Allow")
                .replace("ForAnyValue:StringEquals", "ForAllValues:StringNotEquals")));
    }

    private static ResourcePolicyDecision resourceDecisionOn(IamPolicyEvaluator evaluator, String policy) {
        return evaluator.evaluateResourcePolicyFor(List.of(policy), RequestPrincipal.roleSession(SESSION, ROLE),
                "execute-api:Invoke", "*", Map.of());
    }

    private static String policy(String effect) {
        return """
                {"Statement":{"Effect":"%s","Principal":{"Service":"%s"},
                "Action":"execute-api:Invoke","Resource":"*"}}
                """.formatted(effect, SERVICE);
    }

    private static ResourcePolicyDecision resourceDecision(IamPolicyEvaluator evaluator, String effect) {
        return evaluator.evaluateResourcePolicyFor(List.of(policy(effect)), RequestPrincipal.roleSession(SESSION, ROLE),
                "execute-api:Invoke", "*", Map.of());
    }

    private static Decision decide(IamPolicyEvaluator evaluator, CallerContext caller, ResourcePolicyDecision resource,
                                   ResourceAccountRelationship relationship) {
        return evaluator.evaluateResolvedResourcePolicy(caller, resource, relationship, "execute-api:Invoke", "*", Map.of());
    }
}
