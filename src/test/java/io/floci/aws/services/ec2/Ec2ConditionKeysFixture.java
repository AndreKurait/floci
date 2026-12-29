package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.UUID;
import java.util.function.Consumer;

/** Users whose policies hold EC2's condition keys, and what the account's root made for them to ask for. */
abstract class Ec2ConditionKeysFixture {
    static final String IMAGE = "ami-1234567890abcdef0";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    Ec2Client admin;

    @BeforeEach
    void open() {
        admin = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(admin::close);
    }

    /** Makes {@code calls} as a user that holds {@code policy}. */
    void as(String policy, Consumer<Ec2Client> calls) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "condition-keys-", "keys", policy);
                Ec2Client caller = AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            calls.accept(caller);
        }
    }

    static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    static String allow(String action) {
        return allow(action, "*", null, null, null);
    }

    static String allow(String action, String resource, String operator, String key, String value) {
        return statement("Allow", action, resource, operator, key, value);
    }

    static String deny(String action, String resource, String operator, String key, String value) {
        return statement("Deny", action, resource, operator, key, value);
    }

    private static String statement(String effect, String action, String resource, String operator, String key,
                                    String value) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\""
                + ("*".equals(resource) ? "*" : "arn:aws:ec2:*:*:" + resource) + "\"" + (operator == null ? ""
                : ",\"Condition\":{\"" + operator + "\":{\"" + key + "\":\"" + value + "\"}}") + "}";
    }

    static Consumer<RunInstancesRequest.Builder> dryRun(Consumer<RunInstancesRequest.Builder> with) {
        return launch -> with.accept(launch.imageId(IMAGE).instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)
                .dryRun(true));
    }

    String instance(Consumer<RunInstancesRequest.Builder> with) {
        String instance = admin.runInstances(dryRun(with).andThen(launch -> launch.dryRun(false))).instances()
                .getFirst().instanceId();
        cleanup.register(() -> admin.terminateInstances(r -> r.instanceIds(instance)));
        return instance;
    }

    /** An instance profile with a role EC2 may take, and its ARN. */
    String profile(String stem) {
        String name = stem + "-" + UUID.randomUUID();
        IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(iam::close);
        iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},
                "Action":"sts:AssumeRole"}]}"""));
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(name)));
        String arn = iam.createInstanceProfile(r -> r.instanceProfileName(name)).instanceProfile().arn();
        cleanup.register(() -> iam.deleteInstanceProfile(r -> r.instanceProfileName(name)));
        iam.addRoleToInstanceProfile(r -> r.instanceProfileName(name).roleName(name));
        cleanup.register(() -> iam.removeRoleFromInstanceProfile(r -> r.instanceProfileName(name).roleName(name)));
        return arn;
    }

    /** The name in the profile's ARN. */
    static String name(String profile) {
        return profile.substring(profile.lastIndexOf('/') + 1);
    }
}
