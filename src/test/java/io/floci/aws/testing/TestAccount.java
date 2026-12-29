package io.floci.aws.testing;

import io.floci.aws.testutil.AwsRequestSigner;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClientBuilder;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2ClientBuilder;
import software.amazon.awssdk.services.appconfig.AppConfigClientBuilder;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * An account that one test alone uses, with SDK clients that call it as its root, or as an administrator where Floci
 * checks signatures. Whatever such a test finds there is its own, so it needs no unique names, no inventory from before
 * it and, unless it starts containers, no clean-up. The clients are closed after the test.
 *
 * <pre>{@code
 * @RegisterExtension
 * final TestAccount account = new TestAccount();
 * private final KinesisClient kinesis = account.client(KinesisClient.builder());
 * }</pre>
 */
public final class TestAccount implements AfterEachCallback {

    private final String id = TestAccounts.randomId();
    private final AwsCredentials administrator = TestAccounts.administrator(id);
    private final List<SdkClient> clients = new ArrayList<>();

    public String id() {
        return id;
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(B builder) {
        return client(builder, Region.US_EAST_1);
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            B builder, Region region) {
        return client(builder, region, administrator);
    }

    /** A client in us-east-1 that calls with {@code credentials}, such as those of a session. */
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            B builder, AwsCredentials credentials) {
        return client(builder, Region.US_EAST_1, credentials);
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            B builder, Region region, AwsCredentials credentials) {
        C client = AwsTestClients.create(builder, credentials, region,
                sendsPatch(builder) ? Apache5HttpClient.builder() : UrlConnectionHttpClient.builder(),
                AwsTestClients.endpoint());
        clients.add(client);
        return client;
    }

    /** Whether the service has operations that are a PATCH, which {@link java.net.HttpURLConnection} cannot send. */
    private static boolean sendsPatch(AwsClientBuilder<?, ?> builder) {
        return builder instanceof ApiGatewayClientBuilder || builder instanceof ApiGatewayV2ClientBuilder
                || builder instanceof AppConfigClientBuilder;
    }

    /** A client in us-east-1 that calls with the temporary credentials AWS STS {@code issued}. */
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            B builder, Credentials issued) {
        return client(builder, AwsSessionCredentials.create(
                issued.accessKeyId(), issued.secretAccessKey(), issued.sessionToken()));
    }

    /** A client in us-east-1 that calls with the {@code key} of a {@link #user}. */
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(
            B builder, AccessKey key) {
        return client(builder, AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey()));
    }

    /** Signs requests to {@code service} in us-east-1 as the administrator. */
    public AwsRequestSigner signer(String service) {
        return AwsRequestSigner.signedAs(administrator.accessKeyId(), administrator.secretAccessKey(), service);
    }

    /** Signs requests to {@code service} in us-east-1 with the {@code key} of a {@link #user}. */
    public static AwsRequestSigner signer(AccessKey key, String service) {
        return AwsRequestSigner.signedAs(key.accessKeyId(), key.secretAccessKey(), service);
    }

    /**
     * A new role of the account that {@code trust} lets be assumed. {@code policy} is the only policy the role has. It
     * has a path, which the ARN of a session of the role leaves out.
     */
    public Role role(String trust, String policy) {
        String name = "role-" + UUID.randomUUID();
        Role role = client(IamClient.builder()).createRole(request -> request.roleName(name).path("/teams/test/")
                .assumeRolePolicyDocument(trust)).role();
        setPolicy(role, policy);
        return role;
    }

    public void setPolicy(Role role, String policy) {
        client(IamClient.builder()).putRolePolicy(request -> request.roleName(role.roleName()).policyName("test")
                .policyDocument(policy));
    }

    public void setTrust(Role role, String trust) {
        client(IamClient.builder()).updateAssumeRolePolicy(request -> request.roleName(role.roleName())
                .policyDocument(trust));
    }

    /** Gives the user of {@code key} {@code policy} in place of the one it had. */
    public void setPolicy(AccessKey key, String policy) {
        client(IamClient.builder()).putUserPolicy(request -> request.userName(key.userName()).policyName("test")
                .policyDocument(policy));
    }

    /** The access key of a new user of the account. {@code policy} is the only policy the user has. */
    public AccessKey user(String policy) {
        String name = "user-" + UUID.randomUUID();
        IamClient iam = client(IamClient.builder());
        iam.createUser(request -> request.userName(name));
        AccessKey key = iam.createAccessKey(request -> request.userName(name)).accessKey();
        setPolicy(key, policy);
        return key;
    }

    /** Signs requests to {@code service} in us-east-1 as a new {@link #user} with {@code policy}. */
    public AwsRequestSigner userSigner(String service, String policy) {
        return signer(user(policy), service);
    }

    /** A client in us-east-1 that calls as a new {@link #user} with {@code policy}. */
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C userClient(
            B builder, String policy) {
        return userClient(builder, Region.US_EAST_1, policy);
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C userClient(
            B builder, Region region, String policy) {
        AccessKey key = user(policy);
        return client(builder, region, AwsBasicCredentials.create(key.accessKeyId(), key.secretAccessKey()));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        clients.forEach(SdkClient::close);
    }
}
