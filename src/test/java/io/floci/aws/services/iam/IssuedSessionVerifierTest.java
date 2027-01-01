package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ClosedAccountLookup;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IssuedSessionVerifier.Identity;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testutil.SigV4aSigning;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IssuedSessionVerifierTest {
    private static final String ACCOUNT = "123456789012";
    private static final String KEY = "ASIAABCDEFGHIJKLMNOP";
    private static final String SECOND_KEY = "ASIAQRSTUVWXYZABCDEF";
    private static final Instant NOW = Instant.parse("2026-10-08T12:00:00Z");
    private static final String TASK_ID = "0123456789abcdef0123456789abcdef";
    private static final String TASK = "arn:aws-us-gov:ecs:us-gov-west-1:" + ACCOUNT + ":task/cluster/" + TASK_ID;
    private static final String SERVICE = "arn:aws-us-gov:ecs:us-gov-west-1:" + ACCOUNT + ":service/cluster/api";
    private static final String LIMIT = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"es:ESHttpGet","Resource":"*"}]}""";
    private final ObjectMapper json = JacksonConfig.jsonMapper();
    /** The ARN of each task ECS runs as {@link #role}, with its service's ARN, null for a task of no service. */
    private final Map<String, String> runningTasks = new HashMap<>();
    private InMemoryStorage<String, SessionCredential> sessions;
    private InMemoryStorage<String, IamRole> roles;
    private InMemoryStorage<String, IamUser> users;
    private IamService iam;
    private IamRole role;
    private IssuedSessionVerifier verifier;

    @BeforeEach
    void prepare() {
        sessions = new InMemoryStorage<>();
        roles = new InMemoryStorage<>();
        users = new InMemoryStorage<>();
        iam = started();
        role = new IamRole();
        role.setRoleName("worker");
        role.setRoleId("AROAABCDEFGHIJKLMNOP");
        role.setArn(AwsArnUtils.Arn.global("aws-us-gov", "iam", ACCOUNT, "role/path/worker").toString());
        roles.put("worker", role);
        issue(KEY, null, false, ACCOUNT, NOW.plusSeconds(3600));
        verifier = new IssuedSessionVerifier(iam, this::runningTask, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private IamService started() {
        return new IamService(users, new InMemoryStorage<>(), roles,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), sessions,
                new RegionResolver("us-gov-west-1", ACCOUNT), false);
    }

    private Optional<RunningTaskLookup.RunningTask> runningTask(String taskArn, String roleArn) {
        return runningTasks.containsKey(taskArn) && role.getArn().equals(roleArn)
                ? Optional.of(new RunningTaskLookup.RunningTask(runningTasks.get(taskArn))) : Optional.empty();
    }

    private void issue(String key, String policy, boolean managed, String origin, Instant expiry) {
        iam.registerAssumeRoleSession(key, "dummy-secret", "dummy-token", role.getArn(), expiry,
                policy, origin, "session", role.getRoleId() + ":session", managed);
    }

    private Map<String, String> proof() throws Exception {
        return proof("20261008T120000Z", "20261008/us-gov-west-1/ExampleService/aws4_request");
    }

    private Map<String, String> proof(String time, String scope) throws Exception {
        String text = "AWS4-HMAC-SHA256\n" + time + "\n" + scope + "\n" + "a".repeat(64);
        String[] parts = scope.split("/");
        String signature = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey("dummy-secret", parts[0], parts[1], parts[2]), text));
        return new HashMap<>(Map.of("correlationId", "test-1", "accessKeyId", KEY,
                "sessionToken", "dummy-token", "stringToSign", text, "signature", signature));
    }

    @Test
    void namesTheTagsOfAVerifiedSessionWithTheTransitiveOnesOfTheSessionBeforeIt() throws Exception {
        assertEquals(Map.of(), verifier.verify(proof()).sessionTags());

        sessions.delete(KEY);
        iam.registerAssumeRoleSession(KEY, "dummy-secret", "dummy-token", role.getArn(), NOW.plusSeconds(3600), null,
                ACCOUNT, "session", role.getRoleId() + ":session", false, null, Map.of("team", "blue"),
                Map.of("client", "a1"));

        Identity identity = verifier.verify(proof());
        assertEquals(Map.of("team", "blue", "client", "a1"), identity.sessionTags());
        assertEquals(Map.of(), verifier.lookup(Map.of("correlationId", "test-1",
                "principalArn", identity.principalArn())).sessionTags(), "only the session's own proof gets them");
    }

    private SessionCredential federatedSession(IamUser issuer) {
        SessionCredential session = new SessionCredential(KEY, "dummy-secret", "dummy-token",
                "arn:aws-us-gov:sts::" + ACCOUNT + ":federated-user/visitor", Instant.now().plusSeconds(3600), LIMIT, ACCOUNT);
        session.setIssuerArn(issuer.getArn());
        session.setIssuerUserId(issuer.getUserId());
        session.setManagedSessionPolicyIds(List.of());
        sessions.put(KEY, session);
        return session;
    }

    @Test
    void verifiesAFederatedUserAndNamesItsLimitsAndWhoIssuedIt() throws Exception {
        IamUser issuer = iam.createUser("issuer", "/");
        federatedSession(issuer).setManagedSessionPolicyArns(List.of("arn:aws-us-gov:iam::aws:policy/ReadOnlyAccess"));

        Identity identity = verifier.verify(proof());
        assertEquals("FEDERATED_USER", identity.kind(), "it may do less than the user, so it is no USER");
        assertEquals("arn:aws-us-gov:sts::" + ACCOUNT + ":federated-user/visitor", identity.principalArn());
        assertEquals(ACCOUNT + ":visitor", identity.principalId());
        assertEquals(issuer.getArn(), identity.issuerArn());
        assertTrue(identity.sessionPolicyPresent());
        assertEquals(LIMIT, identity.sessionPolicy());
        assertEquals(List.of("arn:aws-us-gov:iam::aws:policy/ReadOnlyAccess"), identity.sessionPolicyArns());
        Map<String, String> forged = proof();
        forged.put("signature", "0".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(forged));
    }

    @Test
    void derivesNoKeyForAFederatedUserAndLooksUpNone() {
        federatedSession(iam.createUser("issuer", "/"));

        assertEquals(List.of(), verifier.derivable(KEY));
        assertThrows(IllegalArgumentException.class,
                () -> verifier.lookup(Map.of("correlationId", "test-1", "accessKeyId", KEY)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"no policy", "a blank policy", "no issuer", "no issuer ID", "the root as issuer",
            "another user of the issuer's name", "no end", "an end that has passed",
            "stored before the IDs of managed policies were recorded"})
    void refusesAFederatedUserWhoseLimitsOrIssuerAreNotKnown(String stored) throws Exception {
        IamUser issuer = iam.createUser("issuer", "/");
        SessionCredential session = federatedSession(issuer);
        verifier.verify(proof());
        switch (stored) {
            case "no policy" -> session.setSessionPolicyDocument(null);
            case "a blank policy" -> session.setSessionPolicyDocument(" ");
            case "no issuer" -> session.setIssuerArn(null);
            case "no issuer ID" -> session.setIssuerUserId(null);
            case "the root as issuer" -> {
                session.setIssuerArn("arn:aws-us-gov:iam::" + ACCOUNT + ":root");
                session.setIssuerUserId(null);
            }
            case "another user of the issuer's name" -> session.setIssuerUserId("AIDAANOTHERUSERSIDXX");
            case "stored before the IDs of managed policies were recorded" -> session.setManagedSessionPolicyIds(null);
            case "no end" -> session.setExpiration(null);
            default -> session.setExpiration(Instant.now().minusSeconds(1));
        }
        sessions.put(KEY, session);

        assertThrows(IllegalArgumentException.class, () -> verifier.verify(proof()));
    }

    /**
     * A session of a role, or of a federated user, that may do everything, with the inline policy, null for none, and
     * the managed ones.
     */
    private void issueWith(boolean federated, String inline, String... managed) {
        sessions.delete(KEY);
        Instant expiry = Instant.now().plusSeconds(3600);
        String everything = allow("\"*\"", "*");
        if (!federated) {
            iam.putRolePolicy("worker", "everything", everything);
            iam.registerAssumeRoleSession(KEY, "dummy-secret", "dummy-token", role.getArn(), expiry, inline, ACCOUNT,
                    "session", role.getRoleId() + ":session", false, null, Map.of(), Map.of(), null, List.of(managed));
            return;
        }
        iam.createUser("issuer", "/");
        iam.putUserPolicy("issuer", "everything", everything);
        iam.registerIssuedSession(KEY, "dummy-secret", "dummy-token",
                "arn:aws-us-gov:sts::" + ACCOUNT + ":federated-user/visitor", expiry, inline, ACCOUNT,
                iam.createAccessKey("issuer").getAccessKeyId(), List.of(managed));
    }

    private String policy(String name) {
        return iam.createPolicy(name, "/", null, LIMIT, null).getArn();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void leavesOutASessionPolicyDeletedSinceAlsoOnceAnotherOneHasItsArn(boolean federated) throws Exception {
        String kept = policy("kept");
        String deleted = policy("deleted");
        issueWith(federated, null, kept, deleted);
        assertEquals(List.of(kept, deleted), verifier.verify(proof()).sessionPolicyArns());

        iam.deletePolicy(deleted);
        assertEquals(List.of(kept), verifier.verify(proof()).sessionPolicyArns());

        assertEquals(deleted, policy("deleted"));
        Identity identity = verifier.verify(proof());
        assertEquals(List.of(kept), identity.sessionPolicyArns());
        assertTrue(identity.sessionPolicyPresent());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesASessionWhoseOnlyPolicyWasDeletedAlsoOnceAnotherOneHasItsArn(boolean federated) throws Exception {
        String only = policy("only");
        issueWith(federated, null, only);
        assertEquals(List.of(only), verifier.verify(proof()).sessionPolicyArns());

        iam.deletePolicy(only);
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(proof()));

        assertEquals(only, policy("only"));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(proof()));
    }

    /** What is named then decides as IAM's own evaluation of the session does. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void namesTheInlineSessionPolicyAloneOnceTheManagedOneWasDeleted(boolean federated) throws Exception {
        String sending = allow("\"sqs:SendMessage\"", "*");
        String managed = iam.createPolicy("managed", "/", null, sending, null).getArn();
        issueWith(federated, LIMIT, managed);
        assertEquals(Decision.ALLOW, decide(iam.resolveCallerContext(KEY), "es:ESHttpGet"));
        assertEquals(Decision.ALLOW, decide(iam.resolveCallerContext(KEY), "sqs:SendMessage"));

        iam.deletePolicy(managed);
        assertEquals(managed, iam.createPolicy("managed", "/", null, sending, null).getArn());
        Identity identity = verifier.verify(proof());
        assertEquals(LIMIT, identity.sessionPolicy());
        assertEquals(List.of(), identity.sessionPolicyArns());
        assertTrue(identity.sessionPolicyPresent());

        CallerContext evaluated = iam.resolveCallerContext(KEY);
        CallerContext named = new CallerContext(evaluated.identityPolicies(), identity.sessionPolicy(), null);
        for (CallerContext caller : List.of(evaluated, named)) {
            assertEquals(Decision.ALLOW, decide(caller, "es:ESHttpGet"));
            assertEquals(Decision.DENY, decide(caller, "sqs:SendMessage"));
        }
    }

    private Decision decide(CallerContext caller, String action) {
        return new IamPolicyEvaluator(json).evaluate(caller, List.of(), action, "*", null);
    }

    /** Floci gives AWS's own policies new IDs at each start, and a federated user's session outlives it. */
    @Test
    void namesAPolicyManagedByAwsAfterARestartToo() throws Exception {
        String readOnly = "arn:aws-us-gov:iam::aws:policy/ReadOnlyAccess";
        issueWith(true, null, readOnly);

        IamService restarted = started();
        assertNotEquals(iam.getPolicy(readOnly).getPolicyId(), restarted.getPolicy(readOnly).getPolicyId());
        assertEquals(List.of(readOnly), new IssuedSessionVerifier(restarted, this::runningTask,
                Clock.fixed(NOW, ZoneOffset.UTC)).verify(proof()).sessionPolicyArns());
    }

    @Test
    void namesWhenAVerifiedSessionWasIssued() throws Exception {
        Instant issued = NOW.minusSeconds(600);
        sessions.get(KEY).orElseThrow().setIssuedAt(issued);

        Identity identity = verifier.verify(proof());
        assertEquals(issued.toString(), identity.issuedAt());
        assertEquals(issued.toString(), json.valueToTree(identity).get("issuedAt").asString());
        assertNull(verifier.lookup(Map.of("correlationId", "test-1", "principalArn", identity.principalArn())).issuedAt(),
                "several sessions can share what a lookup names");

        sessions.get(KEY).orElseThrow().setIssuedAt(null);
        assertFalse(json.valueToTree(verifier.verify(proof())).has("issuedAt"), "a record from before it was kept");
    }

    @Test
    void verifiesOriginalProofAndReturnsOnlySafeCurrentIdentity() throws Exception {
        Identity identity = verifier.verify(proof());
        assertEquals("Verify", identity.operation());
        assertEquals("ASSUMED_ROLE", identity.kind());
        assertEquals(role.getArn(), identity.roleArn());
        assertEquals(role.getRoleId(), identity.roleId());
        assertEquals(ACCOUNT, identity.originAccountId());
        assertTrue(identity.principalArn().endsWith(":assumed-role/worker/session"));
        assertFalse(identity.sessionPolicyPresent());
        String response = json.writeValueAsString(identity);
        for (String privateValue : List.of(KEY, "dummy-token", "dummy-secret", proof().get("signature"))) {
            assertFalse(response.contains(privateValue));
        }
    }

    @Test
    void verifiesTheSessionOfARoleThatAServiceAssumedForAWorkload() throws Exception {
        sessions.delete(KEY);
        SessionCredential session = new SessionCredential(KEY, "dummy-secret", "dummy-token",
                role.getArn(), NOW.plusSeconds(3600), null, ACCOUNT);
        session.setRoleSessionName("worker-1");
        session.setAssumedRoleId(role.getRoleId() + ":worker-1");
        iam.registerServiceAssumedRoleSession(session);

        Identity identity = verifier.verify(proof());

        assertEquals("ASSUMED_ROLE", identity.kind());
        assertTrue(identity.principalArn().endsWith(":assumed-role/worker/worker-1"));
        assertEquals(1, verifier.current(KEY).size());
    }

    @Test
    void verifiesTheSessionThatAnIdentityPoolGivesItsUser() throws Exception {
        sessions.delete(KEY);
        iam.registerCognitoIdentitySession(ACCOUNT, KEY, "dummy-secret", "dummy-token", role.getArn(),
                NOW.plusSeconds(3600), "{\"Statement\": []}", List.of(), ACCOUNT, "CognitoIdentityCredentials",
                role.getRoleId() + ":CognitoIdentityCredentials", Map.of("aud", List.of("us-gov-west-1:pool")),
                Map.of(), List.of());

        Identity identity = verifier.verify(proof());

        assertEquals("ASSUMED_ROLE", identity.kind());
        assertTrue(identity.principalArn().endsWith(":assumed-role/worker/CognitoIdentityCredentials"));
        assertTrue(identity.sessionPolicyPresent());
        assertEquals(1, verifier.current(KEY).size());
    }

    @Test
    void verifiesTheSessionOfAJobsRoleForAsLongAsTheJobHasIt() throws Exception {
        issueToAJob();
        assertThrows(RuntimeException.class, () -> verifier.verify(proof()), "a function's session is not one");

        iam.markAssumedForWorkload(ACCOUNT, KEY);

        Identity identity = verifier.verify(proof());
        assertEquals("ASSUMED_ROLE", identity.kind());
        assertEquals("job-1", identity.roleSessionName());
        assertTrue(identity.principalArn().endsWith(":assumed-role/worker/job-1"));
        assertEquals("2026-10-08T13:00:00Z", identity.expiresAt(), "an hour from the answer");
        assertEquals(identity.expiresAt(), verifier.lookup(Map.of("correlationId", "test-1",
                "principalArn", identity.principalArn())).expiresAt());
        assertEquals(1, verifier.current(KEY).size());

        iam.unregisterSession(ACCOUNT, KEY);
        assertThrows(RuntimeException.class, () -> verifier.verify(proof()));
    }

    @Test
    void marksOnlyTheSessionsOfTheWorkloadsOwnAccount() throws Exception {
        issueToAJob();

        iam.markAssumedForWorkload("999999999999", KEY);

        assertThrows(RuntimeException.class, () -> verifier.verify(proof()));
    }

    private void issueToAJob() {
        sessions.delete(KEY);
        iam.registerLambdaExecutionRoleSession(ACCOUNT, KEY, "dummy-secret", "dummy-token", role.getArn(), "job-1",
                role.getRoleId() + ":job-1");
    }

    private SessionCredential issueInstanceProfile() {
        sessions.delete(KEY);
        SessionCredential session = new SessionCredential(KEY, "dummy-secret", "dummy-token",
                role.getArn(), NOW.plusSeconds(3600), null, ACCOUNT);
        session.setEc2InstanceId("i-0123456789abcdef0");
        session.setEc2RoleId(role.getRoleId());
        session.setAssumedRoleId(role.getRoleId() + ":" + session.getEc2InstanceId());
        iam.registerEc2InstanceSession(session);
        return session;
    }

    @Test
    void verifiesNativeInstanceProfileWithoutReclassifyingItAsAssumeRole() throws Exception {
        SessionCredential session = issueInstanceProfile();
        Identity identity = verifier.verify(proof());
        assertEquals("EC2_INSTANCE_PROFILE", identity.kind());
        assertEquals(session.getEc2InstanceId(), identity.roleSessionName());
        assertEquals(role.getRoleId() + ":" + session.getEc2InstanceId(), identity.principalId());
        assertTrue(identity.principalArn().endsWith("/worker/" + session.getEc2InstanceId()));
        assertEquals(identity.principalArn(), verifier.lookup(Map.of(
                "correlationId", "lookup", "accessKeyId", KEY)).principalArn());
        String response = json.writeValueAsString(identity);
        for (String privateValue : List.of(KEY, "dummy-token", "dummy-secret", proof().get("signature"))) {
            assertFalse(response.contains(privateValue));
        }
        sessions.delete(KEY);
        Map<String, String> request = proof();
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"accessKeyId", "sessionToken", "stringToSign", "signature"})
    void verifiesEveryInstanceProfileProofField(String field) throws Exception {
        issueInstanceProfile();
        Map<String, String> request = proof();
        request.put(field, field.equals("signature") ? "0".repeat(64) : request.get(field) + "x");
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"instance", "role-id", "principal", "origin", "expired", "nonexpiring",
            "mixed-assume-role", "mixed-lambda", "role-replaced", "policy"})
    void refusesInvalidOrMixedInstanceProfileIssuance(String mutation) throws Exception {
        SessionCredential session = issueInstanceProfile();
        switch (mutation) {
            case "instance" -> session.setEc2InstanceId("i-invalid");
            case "role-id" -> session.setEc2RoleId("AROADIFFERENT");
            case "principal" -> session.setAssumedRoleId(role.getRoleId() + ":another-instance");
            case "origin" -> session.setOriginAccountId("999999999999");
            case "expired" -> session.setExpiration(NOW);
            case "nonexpiring" -> session.setExpiration(null);
            case "mixed-assume-role" -> session.setAssumeRoleIssued(true);
            case "mixed-lambda" -> session.setLambdaExecutionRole(true);
            case "role-replaced" -> role.setRoleId("AROAREPLACEMENT");
            case "policy" -> session.setManagedSessionPolicyPresent(true);
            default -> fail();
        }
        Map<String, String> request = proof();
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
        assertThrows(IllegalArgumentException.class,
                () -> verifier.lookup(Map.of("correlationId", "lookup", "accessKeyId", KEY)));
    }

    private SessionCredential issueTaskRole(String key, String workloadArn, Instant expiry) {
        sessions.delete(KEY);
        SessionCredential session = new SessionCredential(key, "dummy-secret", "dummy-token",
                role.getArn(), expiry, null, ACCOUNT);
        session.setEcsTaskArn(workloadArn);
        session.setIssuedAt(NOW.minusSeconds(60));
        session.setRoleSessionName(TASK_ID);
        session.setAssumedRoleId(role.getRoleId() + ":" + TASK_ID);
        iam.registerEcsTaskRoleSession(session);
        return session;
    }

    private Map<String, Object> taskRoleIdentity(String correlationId, String operation) {
        Map<String, Object> identity = new HashMap<>(Map.ofEntries(Map.entry("correlationId", correlationId),
                Map.entry("operation", operation), Map.entry("kind", "ECS_TASK_ROLE"),
                Map.entry("accountId", ACCOUNT), Map.entry("originAccountId", ACCOUNT),
                Map.entry("roleArn", role.getArn()), Map.entry("roleId", role.getRoleId()),
                Map.entry("roleSessionName", TASK_ID),
                Map.entry("principalArn", "arn:aws-us-gov:sts::" + ACCOUNT + ":assumed-role/worker/" + TASK_ID),
                Map.entry("principalId", role.getRoleId() + ":" + TASK_ID),
                Map.entry("expiresAt", NOW.plusSeconds(3600).toString()),
                Map.entry("sessionPolicyPresent", false)));
        if (operation.equals("Verify")) {
            identity.put("issuedAt", NOW.minusSeconds(60).toString());
        }
        return identity;
    }

    @Test
    void verifiesAServiceTasksRoleSessionAndNamesItsService() throws Exception {
        runningTasks.put(TASK, SERVICE);
        issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        Map<String, Object> expected = taskRoleIdentity("test-1", "Verify");
        expected.put("ecsServiceArn", SERVICE);
        assertEquals(expected, json.convertValue(verifier.verify(proof()), Map.class));
        assertEquals("ECS_TASK_ROLE", verifier.verify(sigV4aProof("20261008/es/aws4_request", "dummy-secret")).kind());
    }

    @Test
    void verifiesAStandaloneTasksRoleSessionWithoutAServiceMember() throws Exception {
        runningTasks.put(TASK, null);
        issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        assertEquals(taskRoleIdentity("test-1", "Verify"), json.convertValue(verifier.verify(proof()), Map.class));
    }

    @Test
    void onlyATaskRoleSessionNamesAService() throws Exception {
        runningTasks.put(TASK, SERVICE);
        assertFalse(json.convertValue(verifier.verify(proof()), Map.class).containsKey("ecsServiceArn"));
        issueInstanceProfile();
        assertFalse(json.convertValue(verifier.verify(proof()), Map.class).containsKey("ecsServiceArn"));
    }

    @Test
    void looksUpATaskRoleSessionByEachSelectorAcrossItsRotation() {
        runningTasks.put(TASK, SERVICE);
        issueTaskRole(SECOND_KEY, TASK, NOW.plusSeconds(7200));
        issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        Map<String, Object> expected = taskRoleIdentity("cold", "Lookup");
        expected.put("ecsServiceArn", SERVICE);
        for (String selector : List.of("principalArn", "principalId")) {
            assertEquals(expected, json.convertValue(verifier.lookup(Map.of("correlationId", "cold",
                    selector, (String) expected.get(selector))), Map.class));
        }
        expected.put("accessKeyId", KEY);
        assertEquals(expected, json.convertValue(
                verifier.lookup(Map.of("correlationId", "cold", "accessKeyId", KEY)), Map.class));
    }

    /** CodeBuild and others issue their sessions as ECS does, each for its own workload's ARN. */
    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws-us-gov:ecs:us-gov-west-1:" + ACCOUNT + ":task/cluster/ffffffffffffffffffffffffffffffff",
            "arn:aws-us-gov:codebuild:us-gov-west-1:" + ACCOUNT + ":build/project:01234567-89ab-cdef-0123-456789abcdef"})
    void refusesASessionWhoseWorkloadIsNoRunningTask(String workloadArn) throws Exception {
        runningTasks.put(TASK, SERVICE);
        issueTaskRole(KEY, workloadArn, NOW.plusSeconds(3600));
        assertRefused();
        issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        assertEquals("ECS_TASK_ROLE", verifier.verify(proof()).kind(), "the same session of the running task is good");
    }

    private void assertRefused() throws Exception {
        Map<String, String> request = proof();
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
        assertThrows(IllegalArgumentException.class,
                () -> verifier.lookup(Map.of("correlationId", "lookup", "accessKeyId", KEY)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"principal", "origin", "expired", "nonexpiring", "nameless", "mixed-assume-role",
            "mixed-lambda", "mixed-lambda-parent", "mixed-instance", "role-replaced", "role-deleted", "policy",
            "managed-policy", "revoked", "stopped"})
    void refusesInvalidOrMixedTaskRoleIssuance(String mutation) throws Exception {
        runningTasks.put(TASK, SERVICE);
        SessionCredential session = issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        switch (mutation) {
            case "principal" -> session.setAssumedRoleId(role.getRoleId() + ":another-task");
            case "origin" -> session.setOriginAccountId("999999999999");
            case "expired" -> session.setExpiration(NOW);
            case "nonexpiring" -> session.setExpiration(null);
            case "nameless" -> session.setRoleSessionName(null);
            case "mixed-assume-role" -> session.setAssumeRoleIssued(true);
            case "mixed-lambda" -> session.setLambdaExecutionRole(true);
            case "mixed-lambda-parent" -> session.setLambdaParentSession(new SessionCredential());
            case "mixed-instance" -> {
                session.setEc2InstanceId("i-0123456789abcdef0");
                session.setEc2RoleId(role.getRoleId());
                session.setAssumedRoleId(role.getRoleId() + ":" + session.getEc2InstanceId());
            }
            case "role-replaced" -> role.setRoleId("AROAREPLACEMENT");
            case "role-deleted" -> roles.delete("worker");
            case "policy" -> session.setSessionPolicyDocument("{}");
            case "managed-policy" -> session.setManagedSessionPolicyPresent(true);
            case "revoked" -> iam.unregisterSession(ACCOUNT, KEY);
            case "stopped" -> runningTasks.remove(TASK);
            default -> fail();
        }
        assertRefused();
    }

    @ParameterizedTest
    @ValueSource(strings = {"accessKeyId", "sessionToken", "stringToSign", "signature"})
    void verifiesEveryTaskRoleProofField(String field) throws Exception {
        runningTasks.put(TASK, SERVICE);
        issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        Map<String, String> request = proof();
        request.put(field, field.equals("signature") ? "0".repeat(64) : request.get(field) + "x");
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
    }

    @Test
    void refusesATaskThatStopsWhileItsProofIsVerified() throws Exception {
        issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        AtomicBoolean asked = new AtomicBoolean();
        IssuedSessionVerifier stopping = new IssuedSessionVerifier(iam, (taskArn, roleArn) -> asked.getAndSet(true)
                ? Optional.empty() : Optional.of(new RunningTaskLookup.RunningTask(SERVICE)),
                Clock.fixed(NOW, ZoneOffset.UTC));
        Map<String, String> request = proof();
        assertThrows(IllegalArgumentException.class, () -> stopping.verify(request));
        assertTrue(asked.get());
    }

    @Test
    void aTaskRoleSessionIsCurrentWhileItsTaskRuns() {
        runningTasks.put(TASK, SERVICE);
        issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
        assertEquals("ECS_TASK_ROLE", verifier.current(KEY).getFirst().kind());
        runningTasks.remove(TASK);
        assertEquals(List.of(), verifier.current(KEY));
    }

    @Test
    void anInstanceProfileSessionWithoutTheIssuanceMarkIsNotCurrent() {
        SessionCredential session = issueInstanceProfile();
        assertEquals(List.of(), verifier.current(KEY), "a stored record is no live IMDS issuance");
        session.setEc2InstanceArn("arn:aws-us-gov:ec2:us-gov-west-1:" + ACCOUNT + ":instance/"
                + session.getEc2InstanceId());
        assertEquals(1, verifier.current(KEY).size());
    }

    @Test
    void anAssumedRoleSessionIsCurrentAndAnUnknownKeyIsNot() {
        assertEquals(1, verifier.current(KEY).size());
        assertEquals(List.of(), verifier.current(SECOND_KEY));
        assertEquals(List.of(), verifier.current(null));
    }

    @SuppressWarnings("unchecked")
    private void close(String accountId) {
        Instance<ClosedAccountLookup> lookup = mock(Instance.class);
        when(lookup.isResolvable()).thenReturn(true);
        when(lookup.get()).thenReturn(accountId::equals);
        iam.closedAccountLookup = lookup;
    }

    @ParameterizedTest
    @ValueSource(strings = {"assumed-role", "instance-profile", "task-role"})
    void aSessionOfAClosedAccountIsRefusedEverywhereTheVerifierAdmitsOne(String kind) throws Exception {
        switch (kind) {
            case "instance-profile" -> issueInstanceProfile().setEc2InstanceArn("arn:aws-us-gov:ec2:us-gov-west-1:"
                    + ACCOUNT + ":instance/i-0123456789abcdef0");
            case "task-role" -> {
                runningTasks.put(TASK, SERVICE);
                issueTaskRole(KEY, TASK, NOW.plusSeconds(3600));
            }
            default -> { }
        }
        Map<String, String> request = proof();
        Map<String, String> lookup = Map.of("correlationId", "lookup", "accessKeyId", KEY);
        assertEquals(1, verifier.current(KEY).size());
        assertEquals(verifier.current(KEY).getFirst().principalArn(), verifier.verify(request).principalArn());
        assertEquals(verifier.current(KEY).getFirst().principalArn(), verifier.lookup(lookup).principalArn());

        close("999999999999");
        assertEquals(1, verifier.current(KEY).size(), "another account's closing leaves this one's sessions");

        close(ACCOUNT);
        assertEquals(List.of(), verifier.current(KEY));
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
        assertThrows(IllegalArgumentException.class, () -> verifier.lookup(lookup));
    }

    @ParameterizedTest
    @ValueSource(strings = {"accessKeyId", "sessionToken", "stringToSign", "signature"})
    void rejectsEachTamperedProofComponent(String field) throws Exception {
        Map<String, String> request = proof();
        request.put(field, field.equals("signature") ? "0".repeat(64) : request.get(field) + "x");
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"20261008T114459Z", "20261008T120501Z", "20260230T120000Z"})
    void refusesStaleFutureAndInvalidTimestamps(String timestamp) throws Exception {
        Map<String, String> request = proof(timestamp, "20261008/us-gov-west-1/sts/aws4_request");
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"20261007/us-gov-west-1/sts/aws4_request", "20261008/us-gov-west-1/sts/wrong",
            "20261008/us-gov-west-1/sts/aws4_request/extra"})
    void refusesNonstandardOrMismatchedScope(String scope) throws Exception {
        Map<String, String> request = proof("20261008T120000Z", scope);
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
    }

    @Test
    void verifiesASigningNameWithADot() throws Exception {
        assertEquals("ASSUMED_ROLE", verifier.verify(
                proof("20261008T120000Z", "20261008/us-gov-west-1/jobs.example/aws4_request")).kind());
        assertEquals("ASSUMED_ROLE", verifier.verify(
                sigV4aProof("20261008/jobs.example/aws4_request", "dummy-secret")).kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unmarked", "lambda", "ec2", "ecs", "presigned", "expired", "nonexpiring", "role-replaced",
            "role-deleted", "origin-missing", "secret-missing", "token-missing"})
    void refusesUnsupportedOrStaleIssuances(String kind) throws Exception {
        SessionCredential session = sessions.get(KEY).orElseThrow();
        switch (kind) {
            case "unmarked" -> session.setAssumeRoleIssued(false);
            case "lambda" -> session.setLambdaExecutionRole(true);
            case "ec2" -> session.setEc2InstanceId("i-example");
            case "ecs" -> session.setEcsTaskArn("task");
            case "presigned" -> session.setPresignedAction("s3:GetObject");
            case "expired" -> session.setExpiration(NOW);
            case "nonexpiring" -> session.setExpiration(null);
            case "role-replaced" -> role.setRoleId("AROAREPLACEMENT");
            case "role-deleted" -> roles.delete("worker");
            case "origin-missing" -> session.setOriginAccountId(null);
            case "secret-missing" -> session.setSecretAccessKey(null);
            case "token-missing" -> session.setSessionToken(null);
            default -> fail();
        }
        Map<String, String> request = proof();
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(request));
        assertThrows(IllegalArgumentException.class, () -> verifier.lookup(Map.of("correlationId", "test", "accessKeyId", KEY)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "replace"})
    void rechecksActualRoleAfterSignatureVerification(String mutation) throws Exception {
        IamService changing = spy(iam);
        AtomicInteger reads = new AtomicInteger();
        doAnswer(invocation -> {
            if (reads.incrementAndGet() == 2) {
                if (mutation.equals("delete")) {
                    roles.delete("worker");
                } else {
                    role.setRoleId("AROAREPLACEMENT");
                }
            }
            return iam.issuedSessionCandidates(KEY);
        }).when(changing).issuedSessionCandidates(KEY);
        Map<String, String> request = proof();
        assertThrows(IllegalArgumentException.class,
                () -> new IssuedSessionVerifier(changing, this::runningTask, Clock.fixed(NOW, ZoneOffset.UTC)).verify(request));
        assertEquals(2, reads.get(), "The initial identity read must succeed before the role changes");
    }

    @Test
    void rejectsRegistryRevocationBetweenVerificationReads() throws Exception {
        IamService changing = spy(iam);
        doReturn(iam.issuedSessionCandidates(KEY), List.of()).when(changing).issuedSessionCandidates(KEY);
        Map<String, String> request = proof();
        assertThrows(IllegalArgumentException.class,
                () -> new IssuedSessionVerifier(changing, this::runningTask, Clock.fixed(NOW, ZoneOffset.UTC)).verify(request));
    }

    @Test
    void lookupSupportsEachExactSelectorWithoutTokenProof() {
        Identity first = verifier.lookup(Map.of("correlationId", "cold", "accessKeyId", KEY));
        assertEquals("Lookup", first.operation());
        for (String selector : List.of("principalArn", "principalId")) {
            String value = selector.equals("principalArn") ? first.principalArn() : first.principalId();
            Map<String, Object> expected = json.convertValue(first, Map.class);
            expected.remove("accessKeyId");
            Map<String, Object> actual = json.convertValue(
                    verifier.lookup(Map.of("correlationId", "cold", selector, value)), Map.class);
            assertEquals(expected, actual);
            assertFalse(actual.containsKey("accessKeyId"));
        }
    }

    @Test
    void exactLookupBindsCurrentStoredKeyAndRefusesMismatchedOrRevokedCandidates() {
        issue(SECOND_KEY, null, false, ACCOUNT, NOW.plusSeconds(1800));
        for (String key : List.of(KEY, SECOND_KEY)) {
            Map<String, Object> response = json.convertValue(
                    verifier.lookup(Map.of("correlationId", "binding", "accessKeyId", key)), Map.class);
            assertEquals(key, response.get("accessKeyId"));
            assertFalse(response.containsValue("dummy-secret"));
            assertFalse(response.containsValue("dummy-token"));
        }
        IamService mismatched = spy(iam);
        doReturn(iam.issuedSessionCandidates(SECOND_KEY)).when(mismatched).issuedSessionCandidates(KEY);
        IssuedSessionVerifier selected = new IssuedSessionVerifier(mismatched, this::runningTask,
                Clock.fixed(NOW, ZoneOffset.UTC));
        assertThrows(IllegalArgumentException.class,
                () -> selected.lookup(Map.of("correlationId", "binding", "accessKeyId", KEY)));
        sessions.delete(KEY);
        assertThrows(IllegalArgumentException.class,
                () -> verifier.lookup(Map.of("correlationId", "binding", "accessKeyId", KEY)));
    }

    @Test
    void lookupConsistentReissuancesReturnsEarliestCurrentExpiry() {
        issue(SECOND_KEY, null, false, ACCOUNT, NOW.plusSeconds(1800));
        Identity identity = verifier.lookup(Map.of("correlationId", "cold", "principalId", role.getRoleId() + ":session"));
        assertEquals(NOW.plusSeconds(1800).toString(), identity.expiresAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"origin", "policy"})
    void lookupRefusesAmbiguousOriginOrRestrictions(String field) {
        issue(SECOND_KEY, field.equals("policy") ? "{}" : null, false,
                field.equals("origin") ? "222222222222" : ACCOUNT, NOW.plusSeconds(1800));
        assertThrows(IllegalArgumentException.class, () -> verifier.lookup(Map.of(
                "correlationId", "cold", "principalId", role.getRoleId() + ":session")));
    }

    @Test
    void policyPresenceIncludesBothInlineAndManagedSessionPolicies() throws Exception {
        issue(KEY, "", false, ACCOUNT, NOW.plusSeconds(3600));
        assertTrue(verifier.verify(proof()).sessionPolicyPresent());
        issue(KEY, null, true, ACCOUNT, NOW.plusSeconds(3600));
        assertTrue(verifier.lookup(Map.of("correlationId", "cold", "accessKeyId", KEY)).sessionPolicyPresent());
    }

    @Test
    void normalIssuanceProvenanceIsNotPersistedAndCannotBeRestored() throws Exception {
        String serialized = json.writeValueAsString(sessions.get(KEY).orElseThrow());
        assertFalse(serialized.contains("assumeRoleIssued"));
        assertFalse(serialized.contains("managedSessionPolicyPresent"));
        SessionCredential restored = json.readValue(serialized, SessionCredential.class);
        assertFalse(restored.isAssumeRoleIssued());
        sessions.put(KEY, restored);
        assertThrows(IllegalArgumentException.class, () -> verifier.lookup(Map.of("correlationId", "cold", "accessKeyId", KEY)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "{\"correlationId\":1}",
            "{\"correlationId\":\"x\",\"accountId\":\"123456789012\"}",
            "{\"correlationId\":\"x\",\"accessKeyId\":\"ASIAABCDEFGHIJKLMNOP\",\"principalId\":\"AROAX:xx\"}",
            "{\"correlationId\":\"x\",\"correlationId\":\"y\",\"accessKeyId\":\"ASIAABCDEFGHIJKLMNOP\"}",
            "{\"correlationId\":\"x\",\"accessKeyId\":\"ASIAABCDEFGHIJKLMNOP\"} {}"})
    void controllerRefusesMalformedLookupWithoutEcho(String body) {
        Response response = new IssuedSessionController(verifier, true).lookup(stream(body));
        assertEquals(400, response.getStatus());
        assertEquals(Map.of("code", "InvalidIssuedSessionRequest"), response.getEntity());
        assertEquals("no-store", response.getHeaderString("Cache-Control"));
    }

    @Test
    void controllerDefaultsOffAndBoundsBodies() {
        assertEquals(404, new IssuedSessionController(verifier, false).lookup(stream("{}")).getStatus());
        assertEquals(404, new IssuedSessionController(verifier, false).verify(stream("{}")).getStatus());
        assertEquals(400, new IssuedSessionController(verifier, true).verify(stream(" ".repeat(16385))).getStatus());
    }

    @Test
    void controllerReturnsOnlyGenericFailureForWrongToken() throws Exception {
        Map<String, String> request = proof();
        request.put("sessionToken", "private-wrong-token");
        Response response = new IssuedSessionController(verifier, true).verify(stream(json.writeValueAsString(request)));
        assertEquals(403, response.getStatus());
        assertEquals(Map.of("code", "IssuedSessionVerificationFailed"), response.getEntity());
    }

    private Map<String, String> sigV4aProof(String scope, String signer) {
        String text = "AWS4-ECDSA-P256-SHA256\n20261008T120000Z\n" + scope + "\n" + "b".repeat(64);
        return new HashMap<>(Map.of("correlationId", "test-4a", "accessKeyId", KEY,
                "sessionToken", "dummy-token", "stringToSign", text,
                "signature", SigV4aSigning.sign(KEY, signer, text)));
    }

    @Test
    void verifiesSigV4aProofWithTheSessionsDerivedKeyPair() {
        Identity identity = verifier.verify(sigV4aProof("20261008/es/aws4_request", "dummy-secret"));
        assertEquals("Verify", identity.operation());
        assertEquals("ASSUMED_ROLE", identity.kind());
        assertEquals(role.getArn(), identity.roleArn());
        assertNull(identity.accessKeyId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other-secret", "token", "region-scope", "date-scope", "hmac-signature", "hash",
            "not-der"})
    void refusesSigV4aProofsTheSessionDidNotSign(String mutation) throws Exception {
        Map<String, String> request = sigV4aProof("20261008/es/aws4_request", "dummy-secret");
        switch (mutation) {
            case "other-secret" -> request = sigV4aProof("20261008/es/aws4_request", "other-secret");
            case "token" -> request.put("sessionToken", "other-token");
            case "region-scope" -> request = sigV4aProof("20261008/us-gov-west-1/es/aws4_request", "dummy-secret");
            case "date-scope" -> request = sigV4aProof("20261007/es/aws4_request", "dummy-secret");
            case "hmac-signature" -> request.put("signature", proof().get("signature"));
            case "hash" -> request.put("stringToSign", request.get("stringToSign").replace("b".repeat(64), "c".repeat(64)));
            default -> request.put("signature", "zz");
        }
        Map<String, String> refused = request;
        assertThrows(IllegalArgumentException.class, () -> verifier.verify(refused));
    }

    @Test
    void controllerAdmitsASigV4aProofWithItsDerEcdsaSignature() throws Exception {
        // A SigV4A signature is a DER-encoded ECDSA P-256 signature (about 140 hex digits), not SigV4's 64.
        Map<String, String> request = sigV4aProof("20261008/es/aws4_request", "dummy-secret");
        assertNotEquals(64, request.get("signature").length());
        Response response = new IssuedSessionController(verifier, true).verify(stream(json.writeValueAsString(request)));
        assertEquals(200, response.getStatus());
        assertEquals("Verify", ((Identity) response.getEntity()).operation());
    }

    @Test
    void controllerRefusesASigV4aProofTheSessionDidNotSignAsAVerificationFailure() throws Exception {
        Map<String, String> request = sigV4aProof("20261008/es/aws4_request", "other-secret");
        Response response = new IssuedSessionController(verifier, true).verify(stream(json.writeValueAsString(request)));
        assertEquals(403, response.getStatus());
        assertEquals(Map.of("code", "IssuedSessionVerificationFailed"), response.getEntity());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sigv4-long", "sigv4a-odd", "sigv4a-short", "sigv4a-long", "sigv4a-non-hex"})
    void controllerKeepsEachAlgorithmsSignatureShape(String mutation) throws Exception {
        Map<String, String> request = switch (mutation) {
            case "sigv4-long" -> {
                Map<String, String> sigV4 = proof();
                sigV4.put("signature", sigV4aProof("20261008/es/aws4_request", "dummy-secret").get("signature"));
                yield sigV4;
            }
            default -> sigV4aProof("20261008/es/aws4_request", "dummy-secret");
        };
        switch (mutation) {
            case "sigv4a-odd" -> request.put("signature", request.get("signature") + "0");
            case "sigv4a-short" -> request.put("signature", "30060201010201");
            case "sigv4a-long" -> request.put("signature", "a".repeat(146));
            case "sigv4a-non-hex" -> request.put("signature", "z".repeat(140));
            default -> { }
        }
        Response response = new IssuedSessionController(verifier, true).verify(stream(json.writeValueAsString(request)));
        assertEquals(400, response.getStatus());
        assertEquals(Map.of("code", "InvalidIssuedSessionRequest"), response.getEntity());
    }

    @Test
    void theLambdaIdentityProofStaysSigV4Only() {
        Map<String, String> request = sigV4aProof("20261008/es/aws4_request", "dummy-secret");
        IssuedSessionVerifier.Snapshot session = verifier.current(KEY).getFirst();
        assertThrows(IllegalArgumentException.class, () -> verifier.verifyProof(
                session, request, Clock.fixed(NOW, ZoneOffset.UTC), 900, 300));
    }

    private static ByteArrayInputStream stream(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }
}
