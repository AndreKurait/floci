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
