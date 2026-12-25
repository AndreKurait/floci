package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.FleetLaunchTemplateOverridesRequest;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a caller needs to make a fleet that launches later, and to end a fleet's instances with it. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2FleetIamIntegrationTest {

    private static final String IMAGE = "ami-12345678";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},
            "Action":"sts:AssumeRole"}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @FunctionalInterface
    private interface Calls {
        void make(Ec2Client admin, String template) throws Exception;
    }

    /**
     * A fleet that launches later may use any of its launches once an instance ends or its capacity changes, so all of
     * them are checked when it is made, those past its target capacity too.
     */
    @Test
    void aLastingFleetIsCheckedOnEveryLaunchItMayMake() throws Exception {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                "ec2:RunInstances","ec2:CreateTags"],"Resource":"*"},{"Effect":"Deny","Action":"ec2:CreateFleet",
                "Resource":"arn:aws:ec2:*:*:instance/*",
                "Condition":{"StringEquals":{"ec2:InstanceType":"t3.large"}}}]}
                """;
        withTemplate((admin, template) -> {
            assertEquals("DryRunOperation", dryRun(policy, template, "instant", 1, "t3.micro", "t3.large"));
            for (String type : List.of("maintain", "request")) {
                assertEquals("UnauthorizedOperation", dryRun(policy, template, type, 1, "t3.micro", "t3.large"));
                assertEquals("DryRunOperation", dryRun(policy, template, type, 1, "t3.micro", "t3.small"));
            }
            assertEquals("UnauthorizedOperation", dryRun(policy, template, "maintain", 0, "t3.micro", "t3.large"));
        });
    }

    @Test
    void aFleetPassesTheRoleItsLaunchTemplateGivesItsInstances() throws Exception {
        String allowed = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ec2:CreateFleet",
                "ec2:RunInstances","ec2:CreateTags"%s],"Resource":"*"}]}""";
        String name = "fleet-" + UUID.randomUUID();
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument(TRUST));
            iam.createInstanceProfile(r -> r.instanceProfileName(name));
            iam.addRoleToInstanceProfile(r -> r.instanceProfileName(name).roleName(name));
            withTemplate((admin, template) -> {
                for (String type : List.of("instant", "maintain")) {
                    assertEquals("DryRunOperation", dryRun(allowed.formatted(""), template, type, 1, "t3.micro"));
                }
                admin.createLaunchTemplateVersion(r -> r.launchTemplateId(template).launchTemplateData(d -> d
                        .imageId(IMAGE).instanceType("t3.micro").iamInstanceProfile(p -> p.name(name))));
                admin.modifyLaunchTemplate(r -> r.launchTemplateId(template).defaultVersion("2"));
                for (String type : List.of("instant", "maintain")) {
                    assertEquals("UnauthorizedOperation", dryRun(allowed.formatted(""), template, "$Default", type, 1,
                            "t3.micro"));
                    assertEquals("DryRunOperation", dryRun(allowed.formatted(",\"iam:PassRole\""), template, "$Default",
                            type, 1, "t3.micro"));
                }
            });
            iam.removeRoleFromInstanceProfile(r -> r.instanceProfileName(name).roleName(name));
            iam.deleteInstanceProfile(r -> r.instanceProfileName(name));
            iam.deleteRole(r -> r.roleName(name));
        }
    }

    /** A lasting fleet's instances are ended by its own service-linked role, an instant one's by the caller. */
    @Test
    void endingAnInstantFleetsInstancesNeedsTheRightToTerminateEach() throws Exception {
        String deletes = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DeleteFleets","Resource":"*"}%s]}""";
        String terminates = """
                ,{"Effect":"Allow","Action":"ec2:TerminateInstances","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"%s"}}}""";
        withTemplate((admin, template) -> {
            String fleet = fleet(admin, template, "instant");
            for (String policy : List.of(deletes.formatted(""), deletes.formatted(terminates.formatted("red")))) {
                try (SignedIamUsers.User user = user(policy); Ec2Client caller = client(user)) {
                    assertEquals("UnauthorizedOperation", code(() -> caller.deleteFleets(r -> r.fleetIds(fleet)
                            .terminateInstances(true))));
                }
            }
            assertEquals("active", state(admin, fleet));
            try (SignedIamUsers.User user = user(deletes.formatted(terminates.formatted("blue")));
                    Ec2Client caller = client(user)) {
                assertTrue(caller.deleteFleets(r -> r.fleetIds(fleet).terminateInstances(true))
                        .unsuccessfulFleetDeletions().isEmpty());
            }

            String lasting = fleet(admin, template, "maintain");
            await().atMost(Duration.ofSeconds(40)).until(() ->
                    !admin.describeFleetInstances(r -> r.fleetId(lasting)).activeInstances().isEmpty());
            try (SignedIamUsers.User user = user(deletes.formatted("")); Ec2Client caller = client(user)) {
                assertTrue(caller.deleteFleets(r -> r.fleetIds(lasting).terminateInstances(true))
                        .unsuccessfulFleetDeletions().isEmpty());
            }
            await().atMost(Duration.ofSeconds(40)).until(() -> "deleted".equals(state(admin, lasting)));
        });
    }

    private void withTemplate(Calls calls) throws Exception {
        try (Ec2Client admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            String template = admin.createLaunchTemplate(r -> r.launchTemplateName("fleet-iam-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId(IMAGE).instanceType("t3.micro").tagSpecifications(tags -> tags
                            .resourceType("instance").tags(tag -> tag.key("team").value("blue")))))
                    .launchTemplate().launchTemplateId();
            try {
                calls.make(admin, template);
            } finally {
                admin.deleteLaunchTemplate(r -> r.launchTemplateId(template));
            }
        }
    }

    private static String fleet(Ec2Client admin, String template, String type) {
        return admin.createFleet(r -> r.type(type).targetCapacitySpecification(t -> t.totalTargetCapacity(1))
                .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateId(template)
                        .version("1")))).fleetId();
    }

    private static String state(Ec2Client admin, String fleet) {
        return admin.describeFleets(r -> r.fleetIds(fleet)).fleets().getFirst().fleetStateAsString();
    }

    private String dryRun(String policy, String template, String type, int capacity, String... instanceTypes)
            throws Exception {
        return dryRun(policy, template, "1", type, capacity, instanceTypes);
    }

    private String dryRun(String policy, String template, String version, String type, int capacity,
                          String... instanceTypes) throws Exception {
        List<FleetLaunchTemplateOverridesRequest> overrides = List.of(instanceTypes).stream()
                .map(kind -> FleetLaunchTemplateOverridesRequest.builder().instanceType(kind).build()).toList();
        try (SignedIamUsers.User user = user(policy); Ec2Client caller = client(user)) {
            return code(() -> caller.createFleet(r -> r.type(type).dryRun(true)
                    .targetCapacitySpecification(t -> t.totalTargetCapacity(capacity))
                    .launchTemplateConfigs(c -> c.launchTemplateSpecification(s -> s.launchTemplateId(template)
                            .version(version)).overrides(overrides))));
        }
    }

    private SignedIamUsers.User user(String policy) throws Exception {
        return SignedIamUsers.createUser(endpoint, "fleet-", "fleet", policy);
    }

    private Ec2Client client(SignedIamUsers.User user) {
        return AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, endpoint);
    }

    private static String code(Runnable call) {
        return assertThrows(Ec2Exception.class, call::run).awsErrorDetails().errorCode();
    }
}
