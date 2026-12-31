package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A forward access session, which a service completing a caller's request in S3 signs with: each of its requests is
 * the caller's, decided on the caller's policies as IAM holds them, and it reaches only the S3 actions and paths it
 * was minted for.
 */
class ForwardAccessSessionTest {

    private static final String ACCOUNT = "000000000000";
    private static final Instant START = Instant.parse("2026-12-19T10:00:00Z");
    private static final String READS_DATA = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject",
            "Resource":"arn:aws:s3:::data/*"}]}""";

    private final ManualClock clock = new ManualClock(START);
    private final IamService iam = new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false, clock);

    @Test
    void eachRequestIsDecidedAsTheCallerWithTheCallersPoliciesAsTheyAreNow() {
        AccessKey key = user("alice", READS_DATA);
        IamService.ForwardAccessCredentials session = mint(key.getAccessKeyId());

        CallerContext forwarded = iam.resolveCallerContext(session.accessKeyId());
        assertEquals(iam.resolveCallerContext(key.getAccessKeyId()).identityPolicies(), forwarded.identityPolicies());
        assertEquals("arn:aws:iam::000000000000:user/alice",
                iam.resolveCallerArns(session.accessKeyId()).orElseThrow().callerArn());

        iam.putUserPolicy("alice", "Deny", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"s3:*","Resource":"*"}]}""");
        assertEquals(2, iam.resolveCallerContext(session.accessKeyId()).identityPolicies().size());
    }

    @Test
    void anAccountRootCallerIsTheRootUnderItsAccountsPolicies() {
        IamService.ForwardAccessCredentials session = mint(ACCOUNT);

        assertEquals(CallerContext.accountRoot().identityPolicies(),
                iam.resolveCallerContext(session.accessKeyId()).identityPolicies());
        assertEquals("arn:aws:iam::000000000000:root",
                iam.resolveCallerArns(session.accessKeyId()).orElseThrow().principalArn());
    }

    @Test
    void theLegacyKeyCallerIsLetThroughAsEverywhere() {
        IamService.ForwardAccessCredentials session = mint("test");

        assertNull(iam.resolveCallerContext(session.accessKeyId()));
        assertTrue(iam.isKnownAccessKey(session.accessKeyId()));
    }

    /** How the key of the caller a session was minted for ends while the session lives. */
    private enum Ending {
        DELETED, DEACTIVATED, EXPIRED
    }

    @ParameterizedTest
    @EnumSource(Ending.class)
    void aCallerWhoseKeyEndsMeanwhileIsAllowedNothingRatherThanNotChecked(Ending ending) {
        String caller = ending == Ending.EXPIRED ? "ASIAENDINGCALLER0001" : user("bob", READS_DATA).getAccessKeyId();
        if (ending == Ending.EXPIRED) {
            iam.registerSessionForAccount(ACCOUNT, caller, "secret", "token", "arn:aws:iam::000000000000:role/R",
                    START.plusSeconds(60), null);
        }
        IamService.ForwardAccessCredentials session = mint(caller);

        switch (ending) {
            case DELETED -> iam.deleteAccessKey("bob", caller);
            case DEACTIVATED -> iam.updateAccessKey("bob", caller, "Inactive");
            case EXPIRED -> clock.advance(Duration.ofMinutes(2));
        }

        CallerContext forwarded = iam.resolveCallerContext(session.accessKeyId());
        assertNotNull(forwarded);
        assertTrue(forwarded.identityPolicies().isEmpty());
        assertEquals(ending == Ending.EXPIRED, iam.sessionEnded(session.accessKeyId()));
    }

    @Test
    void aCallerWhoseSessionHasEndedGetsNone() {
        iam.registerSessionForAccount(ACCOUNT, "ASIAENDEDCALLER00001", "secret", "token",
                "arn:aws:iam::000000000000:role/R", START.plusSeconds(60), null);
        clock.advance(Duration.ofMinutes(2));

        AwsException refused = assertThrows(AwsException.class, () -> mint("ASIAENDEDCALLER00001"));
        assertEquals("ExpiredTokenException", refused.getErrorCode());
    }

    @Test
    void theSessionEndsWhenUnregisteredAndAtItsLifetime() {
        AccessKey key = user("carol", READS_DATA);
        IamService.ForwardAccessCredentials ended = mint(key.getAccessKeyId());
        IamService.ForwardAccessCredentials expiring = mint(key.getAccessKeyId());
        assertTrue(iam.forwardAccess(ended.accessKeyId()).isPresent());

        iam.unregisterSession(ACCOUNT, ended.accessKeyId());
        assertFalse(iam.forwardAccess(ended.accessKeyId()).isPresent());
        assertFalse(iam.isKnownAccessKey(ended.accessKeyId()));

        clock.advance(Duration.ofMinutes(31));
        assertFalse(iam.forwardAccess(expiring.accessKeyId()).isPresent());
        assertTrue(iam.isExpiredSession(expiring.accessKeyId(), clock.instant()));
    }

    @Test
    void theSessionsAccountIsItsCallersAndItsSecretIsItsOwn() {
        AccessKey key = user("dave", READS_DATA);
        IamService.ForwardAccessCredentials session = mint(key.getAccessKeyId());

        assertTrue(session.accessKeyId().startsWith("ASIA"));
        assertEquals(ACCOUNT, iam.resolveAccountId(session.accessKeyId()).orElseThrow());
        // Its secret verifies at S3's own signature checks alone; every other verifier finds none.
        assertEquals(session.secretAccessKey(),
                iam.findSecretKeyForVerification(session.accessKeyId(), session.sessionToken(), "s3").orElseThrow());
        assertTrue(iam.findSecretKey(session.accessKeyId(), session.sessionToken()).isEmpty());
        assertTrue(iam.findSecretKey(session.accessKeyId()).isEmpty());
        assertTrue(iam.findSecretKeyInAnyAccount(session.accessKeyId(), session.sessionToken()).isEmpty());
        assertFalse(session.secretAccessKey().equals(key.getSecretAccessKey()));
        assertFalse(session.toString().contains(session.secretAccessKey()));
    }

    @Test
    void itReachesS3AloneAndOnlyItsActionsAndPaths() {
        IamService.ForwardAccess reach = new IamService.ForwardAccess("AKIACALLER", "athena.amazonaws.com",
                List.of("data/events/"), List.of("results/q/1.csv"));

        assertTrue(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::data/events/p1.csv"), null));
        assertTrue(reach.permits("s3", "s3:ListBucket", List.of("arn:aws:s3:::data"), "events/"));
        assertTrue(reach.permits("s3", "s3:GetBucketLocation", List.of("arn:aws:s3:::data"), null));
        assertTrue(reach.permits("s3", "s3:PutObject", List.of("arn:aws:s3:::results/q/1.csv"), null));
        assertTrue(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::results/q/1.csv"), null));

        assertFalse(reach.permits("sts", "sts:GetCallerIdentity", List.of("*"), null));
        assertFalse(reach.permits("iam", "iam:ListUsers", List.of("*"), null));
        assertFalse(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::data/other/p1.csv"), null));
        assertFalse(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::other/events/p1.csv"), null));
        assertFalse(reach.permits("s3", "s3:ListBucket", List.of("arn:aws:s3:::data"), ""));
        assertFalse(reach.permits("s3", "s3:PutObject", List.of("arn:aws:s3:::data/events/p2.csv"), null));
        assertFalse(reach.permits("s3", "s3:DeleteObject", List.of("arn:aws:s3:::results/q/1.csv"), null));
        assertFalse(reach.permits("s3", "s3:PutBucketPolicy", List.of("arn:aws:s3:::data"), null));
        assertFalse(reach.permits("s3", "s3:GetObject", List.of(), null));
        assertFalse(reach.permits("s3", null, List.of("arn:aws:s3:::data/events/p1.csv"), null));
    }

    @Test
    void aPathAdmitsItsOwnKeyAndWhatIsUnderItButNoSiblingSharingItsCharacters() {
        IamService.ForwardAccess reach = new IamService.ForwardAccess("AKIACALLER", "athena.amazonaws.com",
                List.of("data/t1", "data/events/"), List.of("results/q/report.parquet"));

        assertTrue(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::data/t1"), null));
        assertTrue(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::data/t1/part-0.parquet"), null));
        assertTrue(reach.permits("s3", "s3:ListBucket", List.of("arn:aws:s3:::data"), "t1/"));
        assertTrue(reach.permits("s3", "s3:ListBucket", List.of("arn:aws:s3:::data"), "t1"));
        assertFalse(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::data/t1-other/part-0.parquet"), null));
        assertFalse(reach.permits("s3", "s3:ListBucket", List.of("arn:aws:s3:::data"), "t1-other/"));
        assertFalse(reach.permits("s3", "s3:ListBucket", List.of("arn:aws:s3:::data"), "events-old/"));
        assertTrue(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::data/events/p1.csv"), null));
        assertFalse(reach.permits("s3", "s3:GetObject", List.of("arn:aws:s3:::data/events-old/p1.csv"), null));
        assertTrue(reach.permits("s3", "s3:PutObject", List.of("arn:aws:s3:::results/q/report.parquet"), null));
        assertFalse(reach.permits("s3", "s3:PutObject", List.of("arn:aws:s3:::results/q/report.parquet.x"), null));
    }

    /** What a role reads for the caller: reads alone, under that role's paths alone, and no more than the session. */
    @Test
    void aRoleReadsItsPathsAndTheCallerEverythingElse() {
        IamService.ForwardAccess reach = new IamService.ForwardAccess("AKIACALLER", "athena.amazonaws.com",
                List.of("orders/", "returns/", "data/events/"), List.of("orders/"),
                Map.of("returns/", "ASIAONE", "data/events/", "ASIATWO"));

        assertEquals(Optional.of("ASIAONE"),
                reach.roleSession("s3:GetObject", List.of("arn:aws:s3:::returns/data/p0.parquet"), null));
        assertEquals(Optional.of("ASIAONE"), reach.roleSession("s3:ListBucket", List.of("arn:aws:s3:::returns"), ""));
        assertEquals(Optional.of("ASIATWO"),
                reach.roleSession("s3:ListBucket", List.of("arn:aws:s3:::data"), "events/"));
        assertEquals(Optional.empty(),
                reach.roleSession("s3:GetObject", List.of("arn:aws:s3:::orders/data/p0.parquet"), null));
        assertEquals(Optional.empty(), reach.roleSession("s3:GetObject", List.of("arn:aws:s3:::data/other"), null));
        assertEquals(Optional.empty(), reach.roleSession("s3:ListBucket", List.of("arn:aws:s3:::data"), ""));
        assertEquals(Optional.empty(),
                reach.roleSession("s3:PutObject", List.of("arn:aws:s3:::returns/data/p0.parquet"), null));
        assertEquals(Optional.empty(), reach.roleSession("s3:GetObject", List.of("arn:aws:s3:::returns/data/p0.parquet",
                "arn:aws:s3:::orders/data/p0.parquet"), null));
        assertEquals(Optional.empty(), reach.roleSession("s3:GetObject", List.of("arn:aws:s3:::returns/data/p0.parquet",
                "arn:aws:s3:::data/events/p1.csv"), null));
        assertEquals(Optional.empty(), reach.roleSession("s3:GetObject", List.of(), null));
    }

    @Test
    void aRolesSessionHasItsPoliciesAndEndsWithTheSessionItReadsFor() {
        AccessKey key = user("erin", READS_DATA);
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"lakeformation.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        String role = iam.createRole("vends", "/", trust, null, 3600, Map.of()).getArn();
        String reads = READS_DATA.replace("arn:aws:s3:::data/*", "arn:aws:s3:::returns/*");
        iam.putRolePolicy("vends", "Reads", reads);
        IamService.ForwardAccessCredentials session = iam.registerForwardAccessSession(ACCOUNT, key.getAccessKeyId(),
                "athena.amazonaws.com", List.of("returns/", "ops/"), List.of(),
                Map.of("returns/", role, "ops/", role), Duration.ofMinutes(30));

        Map<String, String> roleReads = iam.forwardAccess(session.accessKeyId()).orElseThrow().roleReads();
        assertEquals(Set.of("returns/", "ops/"), roleReads.keySet());
        String roleSession = roleReads.get("returns/");
        assertEquals(roleSession, roleReads.get("ops/"));
        assertEquals(List.of(reads), iam.resolveCallerContext(roleSession).identityPolicies());
        assertEquals(role, iam.resolveCallerArns(roleSession).orElseThrow().principalArn());
        assertTrue(iam.findSecretKey(roleSession).isEmpty());

        iam.unregisterSession(ACCOUNT, session.accessKeyId());
        assertFalse(iam.isKnownAccessKey(session.accessKeyId()));
        assertFalse(iam.isKnownAccessKey(roleSession));
    }

    private AccessKey user(String name, String policy) {
        iam.createUser(name, "/");
        iam.putUserPolicy(name, "Reads", policy);
        return iam.createAccessKey(name);
    }

    private IamService.ForwardAccessCredentials mint(String callerAccessKeyId) {
        return iam.registerForwardAccessSession(ACCOUNT, callerAccessKeyId, "athena.amazonaws.com",
                List.of("data/events/"), List.of("results/q/1.csv"), Duration.ofMinutes(30));
    }
}
