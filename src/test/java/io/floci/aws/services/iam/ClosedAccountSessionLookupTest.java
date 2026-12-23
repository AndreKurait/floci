package io.floci.aws.services.iam;

import io.floci.aws.core.common.ClosedAccountLookup;
import io.floci.aws.services.iam.model.LambdaExecutionBinding;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import io.floci.aws.testutil.S3OnlySessions.Fixture;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The sessions of an account that is closed or purged are accepted by no lookup that takes a credential for its holder:
 * not for their secret, and not for the identity they stand for. A lookup that only narrows what a session may do goes
 * on narrowing it, since an empty answer there means no restriction.
 */
class ClosedAccountSessionLookupTest {

    private static final String ACCOUNT = S3OnlySessions.ACCOUNT;
    private static final String OTHER_ACCOUNT = "999999999999";
    private static final String INSTANCE_ID = "i-0123456789abcdef0";
    private static final String INSTANCE_ARN = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/" + INSTANCE_ID;
    private static final String LAMBDA_ARN = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:fn";

    private Fixture fixture;
    private IamService iam;
    private SessionCredential profile;
    private SessionCredential identity;
    private SessionCredential lambda;

    @BeforeEach
    void prepare() {
        fixture = S3OnlySessions.create();
        iam = fixture.iam();
        Instant expiration = Instant.now().plusSeconds(3600);
        profile = new SessionCredential("ASIAEC2PROFILE000001", "profile-secret-0123456789abcdef", "profile-token",
                S3OnlySessions.ROLE_ARN, expiration, null, ACCOUNT);
        profile.setEc2InstanceId(INSTANCE_ID);
        profile.setEc2RoleId("AROAEC2ROLE0000000001");
        profile.setEc2InstanceArn(INSTANCE_ARN);
        iam.registerEc2InstanceSession(profile);
        identity = new SessionCredential("ASIAEC2IDENTITY00001", "identity-secret-0123456789abcdef",
                "identity-token", "arn:aws:iam::" + ACCOUNT + ":role/aws:ec2-instance", expiration, null, ACCOUNT);
        identity.setEc2InstanceId(INSTANCE_ID);
        identity.setEc2InstanceArn(INSTANCE_ARN);
        identity.setRoleSessionName(INSTANCE_ID);
        identity.setAssumedRoleId(ACCOUNT + ":aws:ec2-instance:" + INSTANCE_ID);
        iam.registerEc2InstanceSession(identity);
        iam.registerLambdaExecutionRoleSession(ACCOUNT, "ASIALAMBDAEXEC000001", "lambda-secret-0123456789abcdef",
                "lambda-token", S3OnlySessions.ROLE_ARN);
        iam.bindLambdaExecution(ACCOUNT, "ASIALAMBDAEXEC000001", new LambdaExecutionBinding(ACCOUNT, "us-east-1", "fn",
                LAMBDA_ARN, "$LATEST", S3OnlySessions.ROLE_ARN, "sha", "revision", null, null));
        lambda = iam.lambdaIdentitySession("ASIALAMBDAEXEC000001").orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private void close(String... accountIds) {
        Set<String> closed = Set.of(accountIds);
        Instance<ClosedAccountLookup> lookup = mock(Instance.class);
        when(lookup.isResolvable()).thenReturn(true);
        when(lookup.get()).thenReturn(closed::contains);
        iam.closedAccountLookup = lookup;
    }

    @Test
    void noAccountIsClosedWhereNothingKnowsOfClosedAccounts() {
        assertFalse(iam.accountClosed(ACCOUNT));
        assertFalse(iam.accountClosed(null));
        assertFalse(iam.accountClosed(" "));
        close(ACCOUNT);
        assertTrue(iam.accountClosed(ACCOUNT));
        assertFalse(iam.accountClosed(OTHER_ACCOUNT));
        assertFalse(iam.accountClosed(null));
        assertFalse(iam.accountClosed(" "));
    }

    @Test
    void aClosedAccountsSessionHasNoSecretInAnyLookup() {
        Credential role = fixture.roleSession();
        Credential s3Backend = fixture.s3Backend();
        assertTrue(iam.findSecretKey(role.accessKeyId()).isPresent());
        assertTrue(iam.findSecretKey(role.accessKeyId(), role.sessionToken()).isPresent());
        assertTrue(iam.findSecretKeyInAnyAccount(role.accessKeyId(), role.sessionToken()).isPresent());
        assertTrue(iam.findSecretKeyForVerification(role.accessKeyId(), role.sessionToken(), "sts").isPresent());
        assertTrue(iam.findSecretKeyForVerification(s3Backend.accessKeyId(), s3Backend.sessionToken(), "s3")
                .isPresent());
        assertTrue(iam.isRoleSession(role.accessKeyId(), role.sessionToken()));

        close(ACCOUNT);

        assertTrue(iam.findSecretKey(role.accessKeyId()).isEmpty());
        assertTrue(iam.findSecretKey(role.accessKeyId(), role.sessionToken()).isEmpty());
        assertTrue(iam.findSecretKeyInAnyAccount(role.accessKeyId(), role.sessionToken()).isEmpty());
        assertTrue(iam.findSecretKeyForVerification(role.accessKeyId(), role.sessionToken(), "sts").isEmpty());
        assertTrue(iam.findSecretKeyForVerification(s3Backend.accessKeyId(), s3Backend.sessionToken(), "s3")
                .isEmpty());
        assertFalse(iam.isRoleSession(role.accessKeyId(), role.sessionToken()));
    }

    @Test
    void aClosedAccountsInstanceSessionsStandForNoIdentity() {
        assertTrue(iam.findSecretKey(profile.getAccessKeyId()).isPresent());
        assertTrue(iam.ec2InstanceProfileSession(profile.getAccessKeyId()).isPresent());
        assertTrue(iam.ec2InstanceIdentitySession(identity.getAccessKeyId()).isPresent());
        assertEquals(INSTANCE_ID, iam.findEc2SessionInstanceId(profile.getAccessKeyId()).orElseThrow());
        assertTrue(iam.findEc2InstanceIdentity(profile.getAccessKeyId(), "profile-token").isPresent());
        assertTrue(iam.findEksSessionIdentity(profile.getAccessKeyId()).isPresent());

        close(ACCOUNT);

        assertTrue(iam.findSecretKey(profile.getAccessKeyId()).isEmpty());
        assertTrue(iam.ec2InstanceProfileSession(profile.getAccessKeyId()).isEmpty());
        assertTrue(iam.ec2InstanceIdentitySession(identity.getAccessKeyId()).isEmpty());
        assertTrue(iam.findEc2SessionInstanceId(profile.getAccessKeyId()).isEmpty());
        assertTrue(iam.findEc2InstanceIdentity(profile.getAccessKeyId(), "profile-token").isEmpty());
        assertTrue(iam.findEksSessionIdentity(profile.getAccessKeyId()).isEmpty());
    }

    @Test
    void aClosedAccountsLambdaExecutionSessionStandsForNoIdentity() {
        assertTrue(iam.findSecretKey(lambda.getAccessKeyId(), "lambda-token").isPresent());
        assertEquals(lambda.getAccessKeyId(), iam.lambdaIdentitySession(lambda.getAccessKeyId()).orElseThrow()
                .getAccessKeyId());

        close(ACCOUNT);

        assertTrue(iam.lambdaIdentitySession(lambda.getAccessKeyId()).isEmpty());
        assertTrue(iam.findSecretKey(lambda.getAccessKeyId(), "lambda-token").isEmpty());
    }

    @Test
    void theSessionsOfAnOpenAccountAreStillAccepted() {
        close(OTHER_ACCOUNT);

        Credential role = fixture.roleSession();
        assertTrue(iam.findSecretKey(role.accessKeyId(), role.sessionToken()).isPresent());
        assertTrue(iam.isRoleSession(role.accessKeyId(), role.sessionToken()));
        assertTrue(iam.ec2InstanceProfileSession(profile.getAccessKeyId()).isPresent());
        assertTrue(iam.ec2InstanceIdentitySession(identity.getAccessKeyId()).isPresent());
        assertTrue(iam.lambdaIdentitySession(lambda.getAccessKeyId()).isPresent());
    }

    /**
     * An empty answer from these means no restriction, so a closed account's session must keep its own: refusing it is
     * what the lookups above do, and the one that decides a request does the rest.
     */
    @Test
    void aClosedAccountsSessionStaysRestrictedWhereALookupOnlyNarrows() {
        Credential presigned = fixture.presigned();
        Credential forwarded = fixture.forwarded();
        Credential role = fixture.roleSession();

        close(ACCOUNT);

        assertTrue(iam.presignedScope(presigned.accessKeyId()).isPresent());
        assertTrue(iam.forwardAccess(forwarded.accessKeyId()).isPresent());
        assertTrue(iam.findSessionExpiration(role.accessKeyId()).isPresent());
        assertTrue(iam.findSessionToken(role.accessKeyId()).isPresent());
    }
}
