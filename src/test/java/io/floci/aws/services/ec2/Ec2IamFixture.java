package io.floci.aws.services.ec2;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.TestAccount;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.iam.IamClient;

import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;

/** An account of the test's own: what its administrator makes, and users that ask for it with the policy they get. */
abstract class Ec2IamFixture {
    static final String IMAGE = "ami-1234567890abcdef0";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    final Ec2Client admin = account.client(Ec2Client.builder());

    /** A client of a new user whose policy has {@code statements}. */
    Ec2Client user(String... statements) {
        return account.userClient(Ec2Client.builder(), policy(statements));
    }

    /** Makes {@code calls} as a user that holds {@code policy}. */
    void as(String policy, Consumer<Ec2Client> calls) {
        as(policy, Region.US_EAST_1, calls);
    }

    void as(String policy, Region region, Consumer<Ec2Client> calls) {
        calls.accept(account.userClient(Ec2Client.builder(), region, policy));
    }

    /** Asserts that the policy of the caller lets it make a request that is a dry run. */
    static void allowed(Executable dryRun) {
        assertAwsError("DryRunOperation", 412, dryRun);
    }

    static void refused(Executable call) {
        assertAwsError("UnauthorizedOperation", 403, call);
    }

    static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    static String allow(String action) {
        return allow(action, "*");
    }

    /** Each of {@code actions} on every resource. */
    static String allowAll(String... actions) {
        return allow(each(actions));
    }

    /** Several actions, or several ARNs, in the place of one. */
    static String each(String... values) {
        return String.join("\",\"", values);
    }

    /** On a resource of EC2 in any account and Region, such as {@code instance/*}, or on each with {@code *}. */
    static String allow(String action, String resource) {
        return statement("Allow", action, resource, "");
    }

    static String allow(String action, String resource, String operator, String key, String value) {
        return statement("Allow", action, resource, condition(operator, Map.of(key, value)));
    }

    /** Where each key of {@code equal} has the value it gives. */
    static String allow(String action, String resource, Map<String, String> equal) {
        return statement("Allow", action, resource, condition("StringEquals", equal));
    }

    static String deny(String action, String resource) {
        return statement("Deny", action, resource, "");
    }

    static String deny(String action, String resource, String operator, String key, String value) {
        return statement("Deny", action, resource, condition(operator, Map.of(key, value)));
    }

    private static String condition(String operator, Map<String, String> keys) {
        return ",\"Condition\":{\"" + operator + "\":{" + keys.entrySet().stream()
                .map(key -> "\"" + key.getKey() + "\":\"" + key.getValue() + "\"").collect(Collectors.joining(","))
                + "}}";
    }

    private static String statement(String effect, String action, String resource, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":[\"" + action + "\"],\"Resource\":[\""
                + ("*".equals(resource) || resource.startsWith("arn:") ? "" : "arn:aws:ec2:*:*:") + resource + "\"]"
                + condition + "}";
    }

    static Consumer<RunInstancesRequest.Builder> dryRun(Consumer<RunInstancesRequest.Builder> with) {
        return launch -> with.accept(launch.imageId(IMAGE).instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)
                .dryRun(true));
    }

    String instance(Consumer<RunInstancesRequest.Builder> with) {
        return admin.runInstances(dryRun(with).andThen(launch -> launch.dryRun(false))).instances().getFirst()
                .instanceId();
    }

    String defaultVpc() {
        return admin.describeVpcs(r -> r.filters(filter -> filter.name("is-default").values("true"))).vpcs()
                .getFirst().vpcId();
    }

    String securityGroup(String name, String vpc) {
        return admin.createSecurityGroup(r -> r.groupName(name).description("a group of the test").vpcId(vpc))
                .groupId();
    }

    /** An instance profile with a role EC2 may take, and its ARN. */
    String profile(String name) {
        IamClient iam = account.client(IamClient.builder());
        iam.createRole(r -> r.roleName(name).assumeRolePolicyDocument(IamTestPolicies.TRUST_POLICY));
        String arn = iam.createInstanceProfile(r -> r.instanceProfileName(name)).instanceProfile().arn();
        iam.addRoleToInstanceProfile(r -> r.instanceProfileName(name).roleName(name));
        return arn;
    }

    static String snapshotOf(Ec2Client ec2, String zone) {
        String volumeId = ec2.createVolume(r -> r.availabilityZone(zone).size(1)).volumeId();
        return ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId();
    }

    /** The name in the profile's ARN. */
    static String name(String profile) {
        return profile.substring(profile.lastIndexOf('/') + 1);
    }
}
