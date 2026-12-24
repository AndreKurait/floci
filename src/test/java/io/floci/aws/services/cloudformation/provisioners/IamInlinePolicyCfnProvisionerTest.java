package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The three types that put one inline policy on one role, user or group, over an IAM service in memory. */
class IamInlinePolicyCfnProvisionerTest {

    private static final String TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    @TempDir
    Path directory;

    private StorageFactory storage;
    private IamService iam;
    private IamInlinePolicyCfnProvisioner provisioner;

    @BeforeEach
    void openIam() {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");
        storage = StorageFactories.open(config, "memory");
        iam = new IamService(storage, config, new RegionResolver("us-east-1", "000000000000"), Clock.systemUTC());
        provisioner = new IamInlinePolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));
        for (String name : new String[] {"first", "second"}) {
            iam.createRole(name, "/", TRUST, null, 3600, Map.of());
            iam.createUser(name, "/");
            iam.createGroup(name, "/");
        }
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aCreatePutsThePolicyAndADeleteTakesItOff(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");

        assertEquals("app|first", resource.getPhysicalId());
        assertEquals(document("s3:Get*"), policies(kind, "first").get("app"));

        provisioner.delete(resource.getResourceType(), resource.getPhysicalId(), "us-east-1");
        assertEquals(Map.of(), policies(kind, "first"));
        provisioner.delete(resource.getResourceType(), resource.getPhysicalId(), "us-east-1");
        provisioner.delete(resource.getResourceType(), "app|gone", "us-east-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void anotherDocumentReplacesTheOldOneInPlaceAndARollbackPutsItBack(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");

        StackResource updated = updated(kind, resource, "app", "first", "s3:Put*");

        assertEquals("app|first", updated.getPhysicalId());
        assertEquals(document("s3:Put*"), policies(kind, "first").get("app"));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(Map.of("app", document("s3:Get*")), policies(kind, "first"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void anotherPrincipalOrNameReplacesThePolicy(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");

        StackResource moved = updated(kind, resource, "app", "second", "s3:Get*");
        assertEquals("app|second", moved.getPhysicalId());
        assertEquals(Map.of("app", document("s3:Get*")), policies(kind, "first"));
        provisioner.completeUpdate(moved);
        assertEquals(Map.of(), policies(kind, "first"));

        JsonNode before = props(kind, "app", "second", "s3:Get*");
        StackResource renamed = provisionUpdate(provisioner, moved, props(kind, "other", "second", "s3:Get*"),
                standalone(moved.getPhysicalId(), before));
        assertEquals("other|second", renamed.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(renamed));
        assertEquals("app|second", renamed.getPhysicalId());
        assertEquals(Map.of("app", document("s3:Get*")), policies(kind, "second"));
    }

    @Test
    void aPolicyTakenOffOutsideTheStackIsPutAgainAndARollbackTakesItOff() {
        StackResource resource = created("Role", "app", "first", "s3:Get*");
        iam.deleteRolePolicy("first", "app");

        StackResource updated = updated("Role", resource, "app", "first", "s3:Put*");

        assertEquals(document("s3:Put*"), policies("Role", "first").get("app"));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(Map.of(), policies("Role", "first"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aPolicyThePrincipalHasAlreadyIsNotOverwritten(String kind) {
        created(kind, "app", "first", "s3:Get*");

        AwsException taken = assertThrows(AwsException.class, () -> created(kind, "app", "first", "s3:*"));

        assertEquals("AlreadyExists", taken.getErrorCode());
        assertEquals(document("s3:Get*"), policies(kind, "first").get("app"));
    }

    @Test
    void aMissingPropertyOrPrincipalIsRefused() {
        for (String missing : new String[] {"PolicyName", "RoleName", "PolicyDocument"}) {
            JsonNode props = json(props("Role", "app", "first", "s3:Get*").toString()
                    .replace("\"" + missing + "\"", "\"Other\""));

            AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("Role"), props, standalone(null, null)));

            assertEquals("AWS::IAM::RolePolicy requires " + missing + ".", refused.getMessage());
        }
        AwsException refused = assertThrows(AwsException.class, () -> created("Role", "app", "gone", "s3:Get*"));
        assertEquals("NoSuchEntity", refused.getErrorCode());
        assertEquals(Map.of(), policies("Role", "first"));
    }

    /** A stack from before the type was provisioned names a policy that was never put. */
    @Test
    void anUpdateOfAStubPutsThePolicy() {
        StackResource stub = resource("Role");
        stub.setPhysicalId("my-stack-Policy-1a2b3c4d");

        StackResource updated = updated("Role", stub, "app", "first", "s3:Get*");

        assertEquals("app|first", updated.getPhysicalId());
        assertEquals(document("s3:Get*"), policies("Role", "first").get("app"));
        provisioner.delete("AWS::IAM::RolePolicy", "my-stack-Policy-1a2b3c4d", "us-east-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void theResourceClaimsThePolicyUnderTheKeyAnIamPolicyResourceUses(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");
        StackResource peer = wroteByIamPolicy(kind, "app", "second", "s3:Get*");

        // Catches: a resource of this type keeping no claim, or one under a key of its own, so that a stack update
        // moving the principal's policy to an AWS::IAM::Policy never saw it and took the new policy off again.
        assertEquals(CfnWrittenPolicy.digest(document("s3:Get*")) + "\tiam:" + kind + ":first:app",
                resource.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        assertEquals(resource.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR).replace("first", "second"),
                peer.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void anUpdateInPlaceClaimsTheNewDocumentAndARollbackClaimsTheOldOne(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");

        StackResource updated = updated(kind, resource, "app", "first", "s3:Put*");

        assertEquals(CfnWrittenPolicy.digest(document("s3:Put*")) + "\tiam:" + kind + ":first:app",
                updated.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(CfnWrittenPolicy.digest(document("s3:Get*")) + "\tiam:" + kind + ":first:app",
                updated.getAttributes().get(CfnWrittenPolicy.CLAIMS_ATTR));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aDeleteLeavesThePolicyAnIamPolicyResourceWroteAndTakesOffAnyOther(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");
        StackResource peer = wroteByIamPolicy(kind, "app", "first", "s3:Put*");

        provisioner.delete(resource, "us-east-1", List.of(peer));

        // Catches: the delete of the resource a stack update moved away from taking off the policy the new resource
        // wrote, a Deny in it too.
        assertEquals(Map.of("app", document("s3:Put*")), policies(kind, "first"));

        putByHand(kind, "first", "app", document("s3:*"));
        provisioner.delete(resource, "us-east-1", List.of(peer));
        assertEquals(Map.of(), policies(kind, "first"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aDeleteTakesOffThePolicyWhenNoPeerClaimsIt(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");
        StackResource claimsAnotherPrincipal = wroteByIamPolicy(kind, "app", "second", "s3:Get*");
        StackResource claimsAnotherName = wroteByIamPolicy(kind, "other", "first", "s3:Get*");
        StackResource claimsNothing = ProvisionContexts.resource("AWS::IAM::Policy", "Peer");

        provisioner.delete(resource, "us-east-1",
                List.of(claimsAnotherPrincipal, claimsAnotherName, claimsNothing));

        // Catches: a peer's claim on a principal or a name that is not this resource's keeping its policy.
        assertEquals(Map.of("other", document("s3:Get*")), policies(kind, "first"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aDeleteWithNoPeersTakesOffThePolicyAsBefore(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");

        provisioner.delete(resource, "us-east-1", List.of());

        assertEquals(Map.of(), policies(kind, "first"));
        provisioner.delete(resource, "us-east-1", List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void theCleanupOfAReplacedResourceLeavesThePolicyAnIamPolicyResourceTookOver(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");
        StackResource moved = updated(kind, resource, "app", "second", "s3:Get*");
        StackResource peer = wroteByIamPolicy(kind, "app", "first", "s3:Put*");

        provisioner.completeUpdate(moved, List.of(peer));

        // Catches: the cleanup of the old principal's policy, which has only the replaced id to go by, taking off the
        // policy another resource wrote there.
        assertEquals(Map.of("app", document("s3:Put*")), policies(kind, "first"));
        assertEquals(Map.of("app", document("s3:Get*")), policies(kind, "second"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void theCleanupOfAReplacedResourceTakesOffTheOldPolicyWhenNoPeerTookItOver(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");
        StackResource moved = updated(kind, resource, "app", "second", "s3:Get*");
        StackResource peer = wroteByIamPolicy(kind, "app", "second", "s3:Get*");

        provisioner.completeUpdate(moved, List.of(peer));

        assertEquals(Map.of(), policies(kind, "first"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void anIamPolicyResourceLeavesWhatAnInlinePolicyResourceWroteTheSame(String kind) {
        StackResource resource = created(kind, "app", "first", "s3:Get*");
        StackResource peer = wroteByIamPolicy(kind, "app", "first", "s3:Get*");

        new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam)).delete(peer, "us-east-1",
                List.of(resource));

        // Catches: the two types keeping their claims under different keys, so that neither saw the other's.
        assertEquals(Map.of("app", document("s3:Get*")), policies(kind, "first"));
    }

    private StackResource wroteByIamPolicy(String kind, String name, String principal, String action) {
        StackResource peer = ProvisionContexts.resource("AWS::IAM::Policy", "Peer");
        new IamPolicyCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam)).provision(peer,
                json("{\"PolicyName\":\"" + name + "\",\"PolicyDocument\":" + document(action) + ",\"" + kind
                        + "s\":[\"" + principal + "\"]}"), standalone(null, null));
        return peer;
    }

    private void putByHand(String kind, String principal, String name, String document) {
        switch (kind) {
            case "Role" -> iam.putRolePolicy(principal, name, document);
            case "User" -> iam.putUserPolicy(principal, name, document);
            default -> iam.putGroupPolicy(principal, name, document);
        }
    }

    private StackResource created(String kind, String name, String principal, String action) {
        StackResource resource = resource(kind);
        provisioner.provision(resource, props(kind, name, principal, action), standalone(null, null));
        return resource;
    }

    private StackResource updated(String kind, StackResource resource, String name, String principal, String action) {
        return provisionUpdate(provisioner, resource, props(kind, name, principal, action),
                standalone(resource.getPhysicalId(), props(kind, "app", "first", "s3:Get*")));
    }

    private static StackResource resource(String kind) {
        return ProvisionContexts.resource("AWS::IAM::" + kind + "Policy", "Policy");
    }

    private Map<String, String> policies(String kind, String principal) {
        return switch (kind) {
            case "Role" -> iam.getRole(principal).getInlinePolicies();
            case "User" -> iam.getUser(principal).getInlinePolicies();
            default -> iam.getGroup(principal).getInlinePolicies();
        };
    }

    private static JsonNode props(String kind, String name, String principal, String action) {
        return json("{\"PolicyName\":\"" + name + "\",\"" + kind + "Name\":\"" + principal + "\",\"PolicyDocument\":"
                + document(action) + "}");
    }

    private static String document(String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"*\"}]}";
    }
}
