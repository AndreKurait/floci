package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;

/** Users of the member's account, for the policies that decide what they do with what the owner shares. */
abstract class RamSharedIamFixture extends RamSharedSubnetFixture {
    static final String ALLOWED = statement("Allow", "ec2:*", "Resource", "*", null);
    static final String REFUSED = "UnauthorizedOperation";

    @TestHTTPResource("/")
    URI baseUri;

    /** A user of the member's account holding {@code statements}, and its client. */
    Ec2Client user(String... statements) {
        String name = EnforcementFixtures.uniqueName("ram-user");
        EnforcementFixtures.UserCredentials key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(member, "iam"), name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(member, "iam"), name, "p",
                EnforcementFixtures.policyOf(String.join(",", statements)));
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.US_EAST_1);
        cleanup.register(client::close);
        return client;
    }

    static String arn(String account, String type, String id) {
        return AwsArnUtils.Arn.of("ec2", "us-east-1", account, type + "/" + id).toString();
    }

    static String allow(String action, String resource) {
        return statement("Allow", action, "Resource", resource, null);
    }

    static String deny(String action, String resource) {
        return statement("Deny", action, "Resource", resource, null);
    }

    static String denyWhenEquals(String action, String resource, String key, String value) {
        return statement("Deny", action, "Resource", resource,
                "{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}");
    }

    static String statement(String effect, String action, String element, String resource, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"" + element + "\":\"" + resource + "\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}";
    }
}
