package io.floci.aws.services.ec2;

import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;

class MetadataHostsTest {

    private static final String ACCOUNT = MetadataHostsFixture.ACCOUNT;
    private static final String FIRST = "172.20.0.5";
    private static final String SECOND = "172.20.0.6";

    private final MetadataHostsFixture fixture = new MetadataHostsFixture();
    private final MetadataHosts hosts = fixture.hosts();

    @Test
    void aContainerIsTheHostItsLabelDescribesAtEachOfItsAddresses() {
        fixture.run("web", fixture.label("web"), FIRST, "10.0.0.9");

        MetadataHost host = hosts.at(FIRST).orElseThrow();

        assertEquals(ACCOUNT, host.getOwnerId());
        assertSame(host, hosts.at("10.0.0.9").orElseThrow());
        assertEquals(FIRST, host.getPrivateIpAddress());
        assertEquals(MetadataHostsFixture.CREATED, host.getLaunchTime());
        assertTrue(hosts.at(SECOND).isEmpty());
        fixture.verifyAskedForTheLabel();
    }

    @Test
    void aContainerFlociMadeIsNoHostWhateverItsWorkloadPutOnIt() {
        Map<String, String> labels = fixture.labels(fixture.label("web"));
        labels.putAll(ContainerStorageHelper.defaultLabels(null));
        fixture.runWithLabels("task", labels, FIRST);

        assertTrue(hosts.at(FIRST).isEmpty());
    }

    @Test
    void aLabelThatComesFromTheImageDoesNotCount() {
        fixture.run("web", fixture.label("web"), FIRST);
        fixture.labelImage("web", fixture.label("web"));

        assertTrue(hosts.at(FIRST).isEmpty());
    }

    @Test
    void aLabelThatCannotBeReadDoesNotCount() {
        fixture.run("web", "{\"accountId\":\"" + ACCOUNT + "\"}", FIRST);

        assertTrue(hosts.at(FIRST).isEmpty());
    }

    @Test
    void anAddressBelongsToWhicheverContainerHasItNow() {
        fixture.role("web", MetadataHostsFixture.EC2_TRUST);
        fixture.role("batch", MetadataHostsFixture.EC2_TRUST);
        fixture.run("web", fixture.label("web"), FIRST);
        assertEquals(List.of("web"), hosts.roleNames(hosts.at(FIRST).orElseThrow()));

        fixture.stop("web");
        assertTrue(hosts.at(FIRST).isEmpty());

        fixture.run("batch", fixture.label("batch"), FIRST);
        assertEquals(List.of("batch"), hosts.roleNames(hosts.at(FIRST).orElseThrow()));
    }

    @Test
    void twoContainersWithOneAddressAreNoHost() {
        fixture.run("web", fixture.label("web"), FIRST);
        fixture.run("batch", fixture.label("batch"), FIRST);

        assertTrue(hosts.at(FIRST).isEmpty());
    }

    @Test
    void aFailureOfDockerRefusesTheRequestAndIsNotRemembered() {
        fixture.run("web", fixture.label("web"), FIRST);
        fixture.failOnce();
        assertTrue(hosts.at(FIRST).isEmpty());

        fixture.failOnceForImages();
        assertTrue(hosts.at(FIRST).isEmpty());

        assertTrue(hosts.at(FIRST).isPresent());
    }

    @Test
    void aContainerThatAsksBeforeDockerListsItIsLookedForAgain() {
        fixture.run("web", fixture.label("web"), FIRST);
        fixture.listNothingOnce();

        assertTrue(hosts.at(FIRST).isPresent());
    }

    @Test
    void aNameWithAStarStandsForTheOneRoleThatBeginsWithIt() {
        fixture.run("web", fixture.label("web-*"), FIRST);
        MetadataHost host = hosts.at(FIRST).orElseThrow();
        fixture.role("batch-1", MetadataHostsFixture.EC2_TRUST);
        fixture.role("/app/web-admin/", "Other", MetadataHostsFixture.EC2_TRUST);
        assertEquals(List.of(), hosts.roleNames(host));
        assertTrue(hosts.credentials(host, "Other", RoleDelivery.IMDS_V2).isEmpty());

        fixture.role("web-1", MetadataHostsFixture.EC2_TRUST);
        assertEquals(List.of("web-1"), hosts.roleNames(host));

        fixture.role("web-2", MetadataHostsFixture.EC2_TRUST);
        assertEquals(List.of(), hosts.roleNames(host));
        assertTrue(hosts.credentials(host, "web-1", RoleDelivery.IMDS_V2).isEmpty());
    }

    @Test
    void aRoleOfEc2IsASessionOfTheInstanceWhichLastsUntilItNeedsAnother() {
        IamRole role = fixture.role("web", MetadataHostsFixture.EC2_TRUST);
        fixture.run("web", fixture.label("web"), FIRST);
        fixture.run("twin", fixture.label("web"), SECOND);
        MetadataHost host = hosts.at(FIRST).orElseThrow();

        SessionCredential first = granted(host, "web", RoleDelivery.IMDS_V2);

        assertEquals("i-0123456789abcdef0", first.getEc2InstanceId());
        assertEquals(role.getArn(), first.getRoleArn());
        assertEquals("arn:aws:ec2:eu-west-1:" + ACCOUNT + ":instance/i-0123456789abcdef0", first.getEc2InstanceArn());
        verify(fixture.iam()).registerEc2InstanceSession(first);
        assertSame(first, granted(host, "web", RoleDelivery.IMDS_V2));
        assertNotEquals(first.getAccessKeyId(), granted(host, "web", RoleDelivery.IMDS_V1).getAccessKeyId());
        assertNotEquals(first.getAccessKeyId(),
                granted(hosts.at(SECOND).orElseThrow(), "web", RoleDelivery.IMDS_V2).getAccessKeyId());

        fixture.clock().advance(Duration.ofSeconds(3200));
        assertSame(first, granted(host, "web", RoleDelivery.IMDS_V2));
        fixture.clock().advance(Duration.ofSeconds(200));
        assertNotEquals(first.getAccessKeyId(), granted(host, "web", RoleDelivery.IMDS_V2).getAccessKeyId());
    }

    @Test
    void aRoleOfAnotherServiceNeedsTheKeysThatServiceWouldSend() {
        IamRole role = fixture.role("worker", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"hosts.example.internal"},
                 "Action":"sts:AssumeRole","Condition":{"ForAnyValue:StringLike":{"hosts.example.internal:fleet":["blue*"]}}}]}
                """);
        fixture.run("blue", fixture.label("worker", "hosts.example.internal", "worker-1", "blue-7"), FIRST);
        fixture.run("green", fixture.label("worker", "hosts.example.internal", "worker-2", "green"), SECOND);

        SessionCredential session = granted(hosts.at(FIRST).orElseThrow(), "worker", RoleDelivery.IMDS_V2);

        assertNull(session.getEc2InstanceId());
        assertEquals(role.getArn(), session.getRoleArn());
        assertEquals("worker-1", session.getRoleSessionName());
        assertEquals(role.getRoleId() + ":worker-1", session.getAssumedRoleId());
        verify(fixture.iam()).registerServiceAssumedRoleSession(session);
        assertRefused("hosts.example.internal", hosts.at(SECOND).orElseThrow(), "worker");
    }

    @Test
    void aTrustPolicyThatNamesAnotherServiceRefusesTheRole() {
        fixture.role("web", MetadataHostsFixture.EC2_TRUST.replace("ec2.", "lambda."));
        fixture.run("web", fixture.label("web"), FIRST);

        assertRefused("ec2.amazonaws.com", hosts.at(FIRST).orElseThrow(), "web");
    }

    @Test
    void aHostGetsNoRoleItsLabelDoesNotName() {
        fixture.role("web", MetadataHostsFixture.EC2_TRUST);
        fixture.role("admin", MetadataHostsFixture.EC2_TRUST);
        fixture.run("web", fixture.label("web"), FIRST);

        assertTrue(hosts.credentials(hosts.at(FIRST).orElseThrow(), "admin", RoleDelivery.IMDS_V2).isEmpty());
    }

    private SessionCredential granted(MetadataHost host, String role, RoleDelivery delivery) {
        MetadataHosts.Answer answer = hosts.credentials(host, role, delivery).orElseThrow();
        assertNull(answer.refusedService());
        return answer.credentials();
    }

    private void assertRefused(String service, MetadataHost host, String role) {
        Optional<MetadataHosts.Answer> answer = hosts.credentials(host, role, RoleDelivery.IMDS_V2);
        assertEquals(Optional.of(new MetadataHosts.Answer(null, service)), answer);
    }
}
