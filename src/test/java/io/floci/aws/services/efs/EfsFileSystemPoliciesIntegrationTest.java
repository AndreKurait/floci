package io.floci.aws.services.efs;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.efs.EfsClient;
import software.amazon.awssdk.services.efs.model.InvalidPolicyException;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a file system policy has to be, and that it may not lock out who sets it. */
@QuarkusTest
class EfsFileSystemPoliciesIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    /** One that every account may keep. */
    private static final String KEPT = policy("""
            "Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "elasticfilesystem:ClientMount\"""");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("efs-policy");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    IamService iam;

    @Inject
    EfsService service;

    private EfsClient efs;
    private String fileSystem;

    @BeforeEach
    void aFileSystemWithAPolicy() {
        efs = stack.client(EfsClient.builder());
        fileSystem = efs.createFileSystem(request -> request.creationToken(uniqueName("policy"))).fileSystemId();
        cleanup.register(() -> RequestScopes.runAs(ACCOUNT, () -> service.deleteFileSystem(REGION, fileSystem)));
        efs.putFileSystemPolicy(request -> request.fileSystemId(fileSystem).policy(KEPT));
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "{", "[]", "\"Allow\"", """
            {"Statement": ["Allow"]}""", """
            {"Statement": {"Effect": "allow", "Principal": "*", "Action": "*"}}""", """
            {"Statement": [{"Effect": "Allow", "Action": "elasticfilesystem:ClientMount"}]}""", """
            {"Statement": [{"Effect": "Allow", "Principal": "*"}]}"""})
    void whatIsNoPolicyIsRefused(String policy) {
        assertRefused(policy);
    }

    @Test
    void aPolicyHasALimitAndIsRequired() {
        assertRefused("{\"Id\": \"" + "a".repeat(20_000) + "\", \"Statement\": []}");
        given().header("Authorization", auth("test", REGION, "elasticfilesystem")).contentType("application/json")
                .when().put("/2015-02-01/file-systems/" + fileSystem + "/policy")
                .then().statusCode(400).body("__type", equalTo("InvalidPolicyException"));
        assertEquals(KEPT, stored());
    }

    /** "will lock out, or prevent, the IAM principal that is making the request" */
    @ParameterizedTest
    @ValueSource(strings = {"""
            "Principal": "*", "Action": "elasticfilesystem:PutFileSystemPolicy\"""", """
            "Principal": {"AWS": "*"}, "Action": "*\"""", """
            "Principal": {"AWS": "000000000000"}, "Action": "elasticfilesystem:Put*", "Resource": "*\"""", """
            "Principal": "*", "NotAction": "elasticfilesystem:ClientMount\"""", """
            "NotPrincipal": {"AWS": "arn:aws:iam::000000000000:role/other"}, "Action": "*\"""", """
            "Principal": "*", "Action": "*",
            "Condition": {"StringEquals": {"aws:PrincipalAccount": "000000000000"}}"""})
    void aPolicyThatLocksTheCallerOutIsRefusedUnlessTheCheckIsBypassed(String denial) {
        String policy = policy("\"Effect\": \"Deny\", " + denial);

        assertRefused(policy);

        efs.putFileSystemPolicy(request -> request.fileSystemId(fileSystem).policy(policy)
                .bypassPolicyLockoutSafetyCheck(true));
        assertEquals(policy, stored());
    }

    /** The policy for encryption in transit among them, which denies nothing to a caller of AWS's endpoint. */
    @ParameterizedTest
    @ValueSource(strings = {"""
            "Principal": {"AWS": "*"}, "Action": "*", "Condition": {"Bool": {"aws:SecureTransport": "false"}}""", """
            "Principal": "*", "Action": "elasticfilesystem:ClientRootAccess\"""", """
            "Principal": {"AWS": "arn:aws:iam::000000000000:user/other"}, "Action": "*\"""", """
            "Principal": "*", "Action": "*",
            "Resource": "arn:aws:elasticfilesystem:us-east-1:000000000000:file-system/fs-other\"""", """
            "Principal": "*", "Action": "*",
            "Condition": {"StringNotEquals": {"aws:PrincipalOrgID": "o-example"}}""", """
            "Principal": "*", "Action": "*", "Condition": {"NotIpAddress": {"aws:SourceIp": "192.0.2.0/24"}}"""})
    void aDenyThatLeavesTheCallerTheActionIsApplied(String denial) {
        String policy = policy("\"Effect\": \"Deny\", " + denial);

        efs.putFileSystemPolicy(request -> request.fileSystemId(fileSystem).policy(policy));

        assertEquals(policy, stored());
    }

    /** The check is about who asks: another one of the account may set the policy that denies a user the action. */
    @Test
    void theCallerIsTheOneWhoSignsTheRequest() {
        String name = uniqueName("efs-policy");
        AccessKey key = SignedIamUsers.createUser(iam, cleanup, ACCOUNT, name, "all", """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"}]}""");
        String policy = policy("\"Effect\": \"Deny\", \"Principal\": {\"AWS\": \"arn:aws:iam::" + ACCOUNT + ":user/"
                + name + "\"}, \"Action\": \"elasticfilesystem:PutFileSystemPolicy\"");

        given().header("Authorization", auth(key.getAccessKeyId(), REGION, "elasticfilesystem"))
                .contentType("application/json").body("{\"Policy\": \"" + policy.replace("\"", "\\\"") + "\"}")
                .when().put("/2015-02-01/file-systems/" + fileSystem + "/policy")
                .then().statusCode(400).body("__type", equalTo("InvalidPolicyException"));
        assertEquals(KEPT, stored());

        efs.putFileSystemPolicy(request -> request.fileSystemId(fileSystem).policy(policy));
        assertEquals(policy, stored());
    }

    @Test
    void aStackAppliesALockoutOnlyWhenItsTemplateBypassesTheCheck() {
        String policy = policy("\"Effect\": \"Deny\", \"Principal\": \"*\", \"Action\": \"*\"");
        String refused = template("\"FileSystemPolicy\": " + policy);
        String applied = template("\"FileSystemPolicy\": " + policy + ", \"BypassPolicyLockoutSafetyCheck\": true");
        String kept = template("\"FileSystemPolicy\": " + KEPT);
        String id = stack.create(kept).outputs().getFirst().outputValue();

        stack.update(refused, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(policyOf(id).contains("ClientMount"), policyOf(id));

        stack.update(applied, "UPDATE_COMPLETE");
        assertTrue(policyOf(id).contains("Deny"), policyOf(id));

        // To go back is to put a policy that leaves the caller the action.
        stack.update(kept, "UPDATE_COMPLETE");
        assertTrue(policyOf(id).contains("ClientMount"), policyOf(id));
    }

    private void assertRefused(String policy) {
        assertThrows(InvalidPolicyException.class,
                () -> efs.putFileSystemPolicy(request -> request.fileSystemId(fileSystem).policy(policy)));
        assertEquals(KEPT, stored());
    }

    private String stored() {
        return policyOf(fileSystem);
    }

    private String policyOf(String id) {
        return efs.describeFileSystemPolicy(request -> request.fileSystemId(id)).policy();
    }

    private static String policy(String statement) {
        return "{\"Version\": \"2012-10-17\", \"Statement\": [{" + statement + "}]}";
    }

    private static String template(String properties) {
        return """
                {"Resources": {"Files": {"Type": "AWS::EFS::FileSystem", "Properties": {%s}}},
                 "Outputs": {"Id": {"Value": {"Ref": "Files"}}}}""".formatted(properties);
    }
}
