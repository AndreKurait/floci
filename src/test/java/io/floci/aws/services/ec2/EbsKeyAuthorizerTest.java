package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Decision;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.kms.KmsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Which key each use of a volume or snapshot needs, for whom and for which encryption context. */
class EbsKeyAuthorizerTest {

    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "111122223333";
    private static final String KEY = "arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String OTHER = "arn:aws:kms:us-west-2:111122223333:key/0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0";
    private static final String CONTEXT = "aws:ebs:id";
    private static final Caller CALLER = Caller.role("arn:aws:iam::111122223333:role/launcher");
    private static final EbsKeyUser USER = EbsKeyUser.of(CALLER);

    private final ForwardedRequestAuthorizer forwarded = mock(ForwardedRequestAuthorizer.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final IamService iam = mock(IamService.class);
    private final KmsService kms = mock(KmsService.class);
    private final EbsKeyAuthorizer keys = new EbsKeyAuthorizer(forwarded, enforcement, iam, kms,
            new RegionResolver(REGION, ACCOUNT));

    @BeforeEach
    void allowEveryUse() {
        when(enforcement.enforces()).thenReturn(true);
        when(forwarded.decide(any(), any(), anyString(), anyString(), anyMap())).thenReturn(new Decision.Allowed());
        when(kms.dataKeyRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
    }

    @Test
    void aVolumeUsesItsOwnKeyAndItsEncryptedSnapshots() {
        assertTrue(keys.mayMake(USER, volume(KEY), null));
        verifyAsked("ec2:Encrypt", KEY, "volume/vol-1", Map.of(CONTEXT, "vol-1"));

        assertTrue(keys.mayMake(USER, volume(KEY), snapshot("snap-1", "vol-0", OTHER)));
        verify(forwarded).decide(CALLER, IamAuthorizedActions.volumeKey("ec2:DecryptSnapshot"), OTHER,
                arn("snapshot/snap-1"), Map.of(CONTEXT, "vol-0"));
        verifyAsked("ec2:Encrypt", KEY, "volume/vol-1", Map.of(CONTEXT, "vol-1"));

        assertTrue(keys.mayMake(USER, volume(KEY), snapshot("snap-1", "vol-0", null)));
        verifyAsked("ec2:EncryptUnencryptedSnapshot", KEY, "volume/vol-1", Map.of(CONTEXT, "vol-1"));
        verifyNoMoreInteractions(forwarded);
    }

    /** "For encrypted snapshots created with ... CopySnapshot ..., Amazon EBS uses the snapshot ID". */
    @Test
    void aCopiedSnapshotIsNamedByItsOwnId() {
        Snapshot copy = snapshot("snap-2", Ec2Service.COPIED_SNAPSHOT_VOLUME_ID, KEY);
        assertTrue(keys.mayMakeCopy(USER, copy));
        verifyAsked("ec2:Encrypt", KEY, "snapshot/snap-2", Map.of(CONTEXT, "snap-2"));
        assertTrue(keys.mayRead(USER, copy));
        verifyAsked("ec2:DecryptSnapshot", KEY, "snapshot/snap-2", Map.of(CONTEXT, "snap-2"));
    }

    @Test
    void anAttachmentNamesTheInstance() {
        assertTrue(keys.mayAttach(USER, volume(KEY), "i-1"));
        verifyAsked("ec2:Attach", KEY, "volume/vol-1", Map.of(CONTEXT, "vol-1", "<InstanceId>", "i-1"));
    }

    @Test
    void aSnapshotKeepingNoKeyIsOfTheAwsManagedOne() {
        Snapshot stored = snapshot("snap-1", "vol-0", null);
        stored.setEncrypted(true);
        assertTrue(keys.mayRead(USER, stored));
        verifyAsked("ec2:DecryptSnapshot", "alias/aws/ebs", "snapshot/snap-1", Map.of(CONTEXT, "vol-0"));
    }

    @Test
    void whatIsNotEncryptedUsesNoKey() {
        Snapshot plain = snapshot("snap-1", "vol-0", null);
        assertTrue(keys.mayMake(USER, volume(null), null));
        assertTrue(keys.mayMake(USER, volume(null), plain));
        assertTrue(keys.mayRead(USER, plain));
        assertTrue(keys.mayMakeCopy(USER, plain));
        assertTrue(keys.mayAttach(USER, volume(null), "i-1"));
        verifyNoInteractions(forwarded, kms);
    }

    @Test
    void aRefusalAMissingKeyAndAnUnusableOneAreAllNo() {
        for (Decision no : new Decision[] {new Decision.Refused("no"), new Decision.NoSuchKey(KEY)}) {
            when(forwarded.decide(any(), any(), anyString(), anyString(), anyMap())).thenReturn(no);
            assertUsesNothing(KEY);
        }
        when(forwarded.decide(any(), any(), anyString(), anyString(), anyMap())).thenReturn(new Decision.Allowed());
        assertUsesNothing(KEY.replace(REGION, "us-east-1"));
        disableKeys();
        assertUsesNothing(KEY);
    }

    /** With enforcement off, or for a caller not checked, only the key itself counts, and no role is made. */
    @Test
    void withoutACallerToCheckTheKeyMustStillBeUsable() {
        assertTrue(keys.mayMake(EbsKeyUser.unchecked(), volume(KEY), null));
        when(enforcement.enforces()).thenReturn(false);
        EbsKeyUser spot = EbsKeyUser.serviceLinkedRole("spot.amazonaws.com");
        assertTrue(keys.mayMake(spot, volume(KEY), null));
        disableKeys();
        assertFalse(keys.mayMake(spot, volume(KEY), null));
        when(enforcement.enforces()).thenReturn(true);
        assertFalse(keys.mayMake(EbsKeyUser.unchecked(), volume(KEY), null));
        verifyNoInteractions(forwarded, iam);
    }

    @Test
    void aServiceLinkedRoleIsMadeToBeAsked() {
        IamRole role = new IamRole();
        role.setArn("arn:aws:iam::111122223333:role/aws-service-role/spot.amazonaws.com/AWSServiceRoleForEC2Spot");
        when(iam.ensureServiceLinkedRole("spot.amazonaws.com", null, null)).thenReturn(role);
        assertTrue(keys.mayMake(EbsKeyUser.serviceLinkedRole("spot.amazonaws.com"), volume(KEY), null));
        verify(forwarded).decide(Caller.role(role.getArn()), IamAuthorizedActions.volumeKey("ec2:Encrypt"), KEY,
                arn("volume/vol-1"), Map.of(CONTEXT, "vol-1"));
    }

    /** A call that says nobody makes it is made as a request nobody signed, which enforcement refuses. */
    @Test
    void theUserIsTheInnermostOneEnteredAndNobodyOutside() {
        assertEquals(Optional.of(Caller.signer(null)), EbsKeyUser.current().caller(iam));
        try (EbsKeyUser.Scope signer = EbsKeyUser.of(Caller.signer("AWS4 a")).enter()) {
            try (EbsKeyUser.Scope launcher = USER.enter()) {
                assertEquals(Optional.of(CALLER), EbsKeyUser.current().caller(iam));
            }
            assertEquals(Optional.of(Caller.signer("AWS4 a")), EbsKeyUser.current().caller(iam));
        }
        assertEquals(Optional.of(Caller.signer(null)), EbsKeyUser.current().caller(iam));
    }

    private void assertUsesNothing(String key) {
        assertFalse(keys.mayMake(USER, volume(key), null));
        assertFalse(keys.mayMake(USER, volume(null), snapshot("snap-1", "vol-0", key)));
        assertFalse(keys.mayRead(USER, snapshot("snap-1", "vol-0", key)));
        assertFalse(keys.mayMakeCopy(USER, snapshot("snap-1", "vol-0", key)));
        assertFalse(keys.mayAttach(USER, volume(key), "i-1"));
    }

    private void disableKeys() {
        when(kms.dataKeyRefusal(anyString(), anyString(), anyString())).thenReturn(Optional.of(new KmsService.KeyRefusal(
                "Disabled", new AwsException("DisabledException", KEY + " is disabled.", 400))));
    }

    private void verifyAsked(String use, String key, String holder, Map<String, String> values) {
        verify(forwarded).decide(CALLER, IamAuthorizedActions.volumeKey(use), key, arn(holder), values);
        clearInvocations(forwarded);
    }

    private static String arn(String resource) {
        return "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":" + resource;
    }

    private static Volume volume(String key) {
        Volume volume = new Volume();
        volume.setVolumeId("vol-1");
        volume.setRegion(REGION);
        volume.setEncrypted(key != null);
        volume.setKmsKeyId(key);
        return volume;
    }

    private static Snapshot snapshot(String id, String volumeId, String key) {
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotId(id);
        snapshot.setVolumeId(volumeId);
        snapshot.setRegion(REGION);
        snapshot.setEncrypted(key != null);
        snapshot.setKmsKeyId(key);
        return snapshot;
    }
}
