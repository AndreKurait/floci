package io.floci.aws.services.ec2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class Ec2InstanceCredentialsTest {
    private static final String ACCOUNT = "123456789012";
    private static final String PROFILE = "arn:aws:iam::123456789012:instance-profile/path/profile";
    private static final Instant NOW = Instant.parse("2026-09-16T10:00:00Z");

    @ParameterizedTest
    @CsvSource({
            "us-east-1, aws", "cn-north-1, aws-cn", "us-gov-west-1, aws-us-gov",
            "us-iso-east-1, aws-iso", "us-isob-east-1, aws-iso-b"
    })
    void identityCredentialsBindTheInstanceRegionAndPartition(String region, String partition) {
        Fixture fixture = fixture();
        fixture.instance.setRegion(region);
        SessionCredential identity = fixture.credentials.identity(fixture.instance, ACCOUNT, NOW).orElseThrow();
        assertEquals("arn:" + partition + ":ec2:" + region + ":" + ACCOUNT + ":instance/i-first",
                identity.getEc2InstanceArn());
        assertEquals("arn:" + partition + ":iam::" + ACCOUNT + ":role/aws:ec2-instance", identity.getRoleArn());
        assertEquals(ACCOUNT + ":aws:ec2-instance:i-first", identity.getAssumedRoleId());
    }

    @Test
    void theRolesCredentialsCarryWhatTheInstanceIs() {
        Fixture fixture = fixture();
        assertEquals(Map.of("ec2:SourceInstanceArn", "arn:aws:ec2:us-east-1:123456789012:instance/i-first",
                "ec2:RoleDelivery", "2.0"), fixture.get(NOW).getCarriedKeys());

        fixture.instance.setVpcId("vpc-1");
        fixture.instance.setPrivateIpAddress("10.0.1.5");
        assertEquals(Map.of("ec2:SourceInstanceArn", "arn:aws:ec2:us-east-1:123456789012:instance/i-first",
                        "ec2:RoleDelivery", "1.0", "aws:Ec2InstanceSourceVpc", "vpc-1",
                        "aws:Ec2InstanceSourcePrivateIPv4", "10.0.1.5"),
                fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V1, NOW).orElseThrow()
                        .credentials().getCarriedKeys());
    }

    @Test
    void profileProvenanceCapturesInstanceRegionAndSurvivesRotation() {
        Fixture fixture = fixture();
        fixture.instance.setRegion("us-west-2");
        SessionCredential first = fixture.get(NOW);
        assertEquals("arn:aws:ec2:us-west-2:123456789012:instance/i-first", first.getEc2InstanceArn());
        SessionCredential rotated = fixture.get(NOW.plusSeconds(3600));
        assertEquals(first.getEc2InstanceArn(), rotated.getEc2InstanceArn());
        fixture.credentials.unregister(fixture.instance);
        verify(fixture.iam).unregisterSession(ACCOUNT, first.getAccessKeyId());
        verify(fixture.iam).unregisterSession(ACCOUNT, rotated.getAccessKeyId());
    }

    @Test
    void identityProvenanceCapturesTheInstancesPartitionWithoutGrantingAProfile() {
        Fixture fixture = fixture();
        fixture.instance.setRegion("cn-north-1");
        fixture.instance.setIamInstanceProfileArn(null);
        SessionCredential identity = fixture.credentials.identity(fixture.instance, ACCOUNT, NOW).orElseThrow();
        assertEquals("arn:aws-cn:ec2:cn-north-1:123456789012:instance/i-first", identity.getEc2InstanceArn());
        assertNull(identity.getEc2RoleId());
        assertTrue(fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V2, NOW).isEmpty());
        fixture.credentials.unregister(fixture.instance);
        verify(fixture.iam).unregisterSession(ACCOUNT, identity.getAccessKeyId());
    }

    @Test
    void missingRegionDoesNotInventInstanceProvenance() {
        Fixture fixture = fixture();
        fixture.instance.setRegion(null);
        assertNull(fixture.get(NOW).getEc2InstanceArn());
        assertNull(fixture.credentials.identity(fixture.instance, ACCOUNT, NOW).orElseThrow().getEc2InstanceArn());
    }

    @Test
    void serializedSessionStateCannotEstablishAnInstancesIdentity() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        SessionCredential restored = mapper.readValue("""
                {"ec2InstanceId":"i-first","ec2RoleId":"AROA-first",
                 "ec2InstanceArn":"arn:aws:ec2:us-east-1:123456789012:instance/i-first"}
                """, SessionCredential.class);
        assertNull(restored.getEc2InstanceArn());
        restored.setEc2InstanceArn("arn:aws:ec2:us-east-1:123456789012:instance/i-first");
        assertFalse(mapper.readTree(mapper.writeValueAsBytes(restored)).has("ec2InstanceArn"));
    }

    @Test
    void credentialsAreRegisteredStableAndRotateWithOverlap() {
        Fixture fixture = fixture();
        SessionCredential first = fixture.get(NOW);
        assertTrue(first.getAccessKeyId().matches("ASIARZPUZDIK[A-P][A-Z2-7]{7}"));
        assertEquals(40, first.getSecretAccessKey().length());
        assertEquals(ACCOUNT, first.getOriginAccountId());
        assertEquals("i-first", first.getEc2InstanceId());
        assertEquals("arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-first", first.getEc2InstanceArn());
        assertEquals(fixture.role.getRoleId(), first.getEc2RoleId());
        assertEquals(NOW.plus(Duration.ofHours(6)), first.getExpiration());
        verify(fixture.iam).registerEc2InstanceSession(first);
        assertSame(first, fixture.get(NOW.plusSeconds(3599)));
        SessionCredential second = fixture.get(NOW.plusSeconds(3600));
        assertNotEquals(first.getAccessKeyId(), second.getAccessKeyId());
        assertNotEquals(first.getSessionToken(), second.getSessionToken());
        verify(fixture.iam, never()).unregisterSession(ACCOUNT, first.getAccessKeyId());
        fixture.get(NOW.plus(Duration.ofHours(6)).minusSeconds(1));
        verify(fixture.iam, never()).unregisterSession(ACCOUNT, first.getAccessKeyId());
        fixture.get(NOW.plus(Duration.ofHours(6)));
        verify(fixture.iam).unregisterSession(ACCOUNT, first.getAccessKeyId());
    }

    @ParameterizedTest
    @CsvSource({
            "'000000000000', QAAAAAAA, [A-P]",
            "'000000000001', QAAAAAAA, [Q-Z2-7]",
            "'123456789012', RZPUZDIK, [A-P]",
            "'123456789013', RZPUZDIK, [Q-Z2-7]",
            "'609629065308', Y34FZKBO, [A-P]",
            "'609629065309', Y34FZKBO, [Q-Z2-7]",
            "'999999999998', 6RVFFB77, [A-P]",
            "'999999999999', 6RVFFB77, [Q-Z2-7]"
    })
    void profileAndIdentityKeysCarryTheirAccountAcrossRotation(String account, String encoded, String parity) {
        Fixture fixture = fixture(account);
        String format = "ASIA" + encoded + parity + "[A-Z2-7]{7}";
        for (Instant time : List.of(NOW, NOW.plusSeconds(3600))) {
            assertTrue(fixture.get(time).getAccessKeyId().matches(format));
            assertTrue(fixture.credentials.identity(fixture.instance, account, time)
                    .orElseThrow().getAccessKeyId().matches(format));
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"test", "123", "1000000000000", "-12345678901"})
    void invalidIdentityAccountDoesNotRegisterCredentials(String account) {
        Fixture fixture = fixture();
        assertThrows(IllegalArgumentException.class,
                () -> fixture.credentials.identity(fixture.instance, account, NOW));
        verify(fixture.iam, never()).registerEc2InstanceSession(any());
    }



    @Test
    void eachMetadataServiceVersionGetsCredentialsOfItsOwn() {
        Fixture fixture = fixture();
        SessionCredential v2 = fixture.get(NOW);
        SessionCredential v1 = fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V1, NOW)
                .orElseThrow().credentials();
        assertNotEquals(v2.getAccessKeyId(), v1.getAccessKeyId());
        assertEquals("2.0", v2.getEc2RoleDelivery());
        assertEquals("1.0", v1.getEc2RoleDelivery());
        assertSame(v2, fixture.get(NOW.plusSeconds(60)));
        assertSame(v1, fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V1,
                NOW.plusSeconds(60)).orElseThrow().credentials());
    }

    @Test
    void unregisterRevokesEveryGenerationAndPreventsLateIssuance() {
        Fixture fixture = fixture();
        SessionCredential first = fixture.get(NOW);
        SessionCredential second = fixture.get(NOW.plusSeconds(3600));
        fixture.instance.setIamInstanceProfileArn(null);
        fixture.credentials.unregister(fixture.instance);
        verify(fixture.iam).unregisterSession(ACCOUNT, first.getAccessKeyId());
        verify(fixture.iam).unregisterSession(ACCOUNT, second.getAccessKeyId());
        fixture.instance.setIamInstanceProfileArn(PROFILE);
        assertTrue(fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V2, NOW).isEmpty());
    }

    @Test
    void roleRemovalAndRecreationDoNotReuseOldCredentials() {
        Fixture fixture = fixture();
        SessionCredential first = fixture.get(NOW);
        fixture.role.setRoleId("AROA-recreated");
        SessionCredential second = fixture.get(NOW.plusSeconds(1));
        assertNotEquals(first.getAccessKeyId(), second.getAccessKeyId());
        verify(fixture.iam).unregisterSession(ACCOUNT, first.getAccessKeyId());
        when(fixture.iam.findInstanceProfile(ACCOUNT, "profile")).thenReturn(Optional.empty());
        assertTrue(fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V2, NOW.plusSeconds(2)).isEmpty());
        verify(fixture.iam).unregisterSession(ACCOUNT, second.getAccessKeyId());
    }

    @Test
    void theRolesTrustIsAskedForEachNewSession() {
        Fixture fixture = fixture();
        fixture.refused(false);
        SessionCredential first = fixture.get(NOW);

        fixture.refused(true);
        assertSame(first, fixture.get(NOW.plusSeconds(3599)));
        assertEquals(new MetadataHosts.Answer(null, "ec2.amazonaws.com"), fixture.answer(NOW.plusSeconds(3600)));
        verify(fixture.iam, times(1)).registerEc2InstanceSession(any());
        verify(fixture.iam, never()).unregisterSession(any(), any());

        fixture.refused(false);
        assertNotEquals(first.getAccessKeyId(), fixture.get(NOW.plusSeconds(3601)).getAccessKeyId());
    }

    @Test
    void withoutAnAuthorizerNoSessionOfTheRoleIsHandedOut() {
        Fixture fixture = fixture();
        Ec2InstanceCredentials unchecked = new Ec2InstanceCredentials(fixture.iam(), null);
        unchecked.register(fixture.instance());

        assertThrows(NullPointerException.class,
                () -> unchecked.get(fixture.instance(), "worker", RoleDelivery.IMDS_V2, NOW));
        verify(fixture.iam(), never()).registerEc2InstanceSession(any());
    }

    @Test
    void aRecreatedRoleThatDoesNotTrustEc2LosesTheOldSessionAndGetsNone() {
        Fixture fixture = fixture();
        SessionCredential first = fixture.get(NOW);
        fixture.role.setRoleId("AROA-recreated");
        fixture.refused(true);

        assertNull(fixture.get(NOW.plusSeconds(1)));

        verify(fixture.iam).unregisterSession(ACCOUNT, first.getAccessKeyId());
        verify(fixture.iam, times(1)).registerEc2InstanceSession(any());
    }

    @Test
    void wrongRoleMissingProfileAndMismatchedProfileArnDoNotIssueCredentials() {
        Fixture fixture = fixture();
        assertTrue(fixture.credentials.get(fixture.instance, "other", RoleDelivery.IMDS_V2, NOW).isEmpty());
        fixture.instance.setIamInstanceProfileArn(PROFILE.replace("path/", "other/"));
        assertTrue(fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V2, NOW).isEmpty());
        fixture.instance.setIamInstanceProfileArn(null);
        assertTrue(fixture.credentials.get(fixture.instance, "worker", RoleDelivery.IMDS_V2, NOW).isEmpty());
        verify(fixture.iam, never()).registerEc2InstanceSession(any());
    }

    @Test
    void concurrentRequestsShareOneSessionAndInstancesRemainIndependent() throws Exception {
        Fixture fixture = fixture();
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Callable<SessionCredential>> requests = IntStream.range(0, 32)
                    .mapToObj(index -> (Callable<SessionCredential>) () -> fixture.get(NOW)).toList();
            List<Future<SessionCredential>> results = executor.invokeAll(requests);
            SessionCredential first = results.getFirst().get();
            for (Future<SessionCredential> result : results) {
                assertSame(first, result.get());
            }
            verify(fixture.iam, times(1)).registerEc2InstanceSession(any());
            Instance other = new Instance();
            other.setInstanceId("i-second");
            other.setIamInstanceProfileArn(PROFILE);
            fixture.credentials.register(other);
            SessionCredential second = fixture.credentials.get(other, "worker", RoleDelivery.IMDS_V2, NOW).orElseThrow()
                    .credentials();
            assertNotEquals(first.getAccessKeyId(), second.getAccessKeyId());
            fixture.credentials.unregister(fixture.instance);
            assertSame(second, fixture.credentials.get(other, "worker", RoleDelivery.IMDS_V2, NOW).orElseThrow()
                    .credentials());
            fixture.credentials.clear();
            verify(fixture.iam).unregisterSession(ACCOUNT, second.getAccessKeyId());
        }
    }

    @Test
    void refreshKeepsProfileCredentialGenerationsAndTheirCleanupOwnership() {
        Fixture fixture = fixture();
        SessionCredential first = fixture.get(NOW);
        SessionCredential second = fixture.get(NOW.plusSeconds(3600));
        Instance refreshed = new Instance();
        refreshed.setInstanceId(fixture.instance.getInstanceId());
        refreshed.setRegion(fixture.instance.getRegion());
        refreshed.setIamInstanceProfileArn(PROFILE);

        fixture.credentials.refresh(fixture.instance, refreshed);
        fixture.credentials.refresh(refreshed, refreshed);
        fixture.credentials.unregister(fixture.instance);

        assertSame(second, fixture.credentials.get(refreshed, "worker", RoleDelivery.IMDS_V2, NOW.plusSeconds(3600))
                .orElseThrow().credentials());
        verify(fixture.iam, never()).unregisterSession(ACCOUNT, first.getAccessKeyId());
        verify(fixture.iam, never()).unregisterSession(ACCOUNT, second.getAccessKeyId());
        fixture.credentials.unregister(refreshed);
        verify(fixture.iam).unregisterSession(ACCOUNT, first.getAccessKeyId());
        verify(fixture.iam).unregisterSession(ACCOUNT, second.getAccessKeyId());
        assertTrue(fixture.credentials.get(refreshed, "worker", RoleDelivery.IMDS_V2, NOW).isEmpty());
    }

    private static Fixture fixture() {
        return fixture(ACCOUNT);
    }

    private static Fixture fixture(String account) {
        IamService iam = mock(IamService.class);
        InstanceProfile profile = new InstanceProfile();
        profile.setArn("arn:aws:iam::" + account + ":instance-profile/path/profile");
        profile.setRoleNames(List.of("worker"));
        IamRole role = new IamRole("AROA-first", "worker", "/nodes/",
                "arn:aws:iam::" + account + ":role/nodes/worker", "{}");
        when(iam.findInstanceProfile(account, "profile")).thenReturn(Optional.of(profile));
        when(iam.findRole(account, "worker")).thenReturn(Optional.of(role));
        Instance instance = new Instance();
        instance.setInstanceId("i-first");
        instance.setRegion("us-east-1");
        instance.setIamInstanceProfileArn(profile.getArn());
        ServiceRoleAuthorizer roles = AllowingAuthorizers.allowServiceRoles();
        Ec2InstanceCredentials credentials = new Ec2InstanceCredentials(iam, roles);
        credentials.register(instance);
        return new Fixture(iam, roles, role, instance, credentials);
    }

    private record Fixture(IamService iam, ServiceRoleAuthorizer roles, IamRole role, Instance instance,
                           Ec2InstanceCredentials credentials) {
        SessionCredential get(Instant now) {
            return answer(now).credentials();
        }

        MetadataHosts.Answer answer(Instant now) {
            return credentials.get(instance, "worker", RoleDelivery.IMDS_V2, now).orElseThrow();
        }

        /** Has EC2 refused the role from now on, or no longer. */
        void refused(boolean refused) {
            when(roles.refusal(role.getArn(), ACCOUNT, "ec2.amazonaws.com",
                    "arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-first", List.of()))
                    .thenReturn(refused ? Optional.of("the role does not trust EC2") : Optional.empty());
        }
    }
}
