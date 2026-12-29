package io.floci.aws.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What the users of an account need on the customer managed keys a service's resources have. Each test has an account
 * of its own, whose root may do everything, and makes a user for each policy it asks about.
 *
 * @param <C> the service's client
 */
public abstract class ServiceKeyTestSupport<C extends SdkClient> {

    @RegisterExtension
    protected final TestAccount account = new TestAccount();

    /** The account that holds a key, or a resource, another account's user asks for. */
    @RegisterExtension
    protected final TestAccount owner = new TestAccount();

    private final Supplier<C> administrator;
    private final BiFunction<Region, AwsCredentials, C> clients;
    private final String service;

    /** The service as the account's root. */
    protected C admin;
    protected KmsClient kms;

    protected <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>> ServiceKeyTestSupport(
            Supplier<B> builder, String... actions) {
        administrator = () -> account.client(builder.get());
        clients = (region, credentials) -> account.client(builder.get(), region, credentials);
        service = EnforcementFixtures.statement("Allow", List.of(actions), "*");
    }

    @BeforeEach
    void createClients() {
        admin = administrator.get();
        kms = account.client(KmsClient.builder());
    }

    /** Calls the service as a new user of the account that has {@code policy}. */
    protected void asUser(String policy, Consumer<C> body) {
        asUser(policy, Region.US_EAST_1, body);
    }

    protected void asUser(String policy, Region region, Consumer<C> body) {
        AccessKey user = account.user(policy);
        body.accept(clients.apply(region, AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey())));
    }

    /** The ARN of a new key of the account. */
    protected String key() {
        return kms.createKey().keyMetadata().arn();
    }

    /** A policy that allows every action of the service, and {@code statements}. */
    protected String service(String... statements) {
        return EnforcementFixtures.policyOf(Stream.concat(Stream.of(service), Stream.of(statements))
                .collect(Collectors.joining(",")));
    }

    /** A policy that allows every action of the service and of AWS KMS. */
    protected String everything() {
        return service(allowed("kms:*", "*"));
    }

    /** {@link #everything} but {@code action} on {@code resource}. */
    protected String denied(String action, String resource) {
        return service(allowed("kms:*", "*"), EnforcementFixtures.statement("Deny", action, resource));
    }

    /** {@link #everything} but {@code action} where {@code condition} holds. */
    protected String deniedWhen(String action, String condition) {
        return service(allowed("kms:*", "*"), """
                {"Effect":"Deny","Action":"%s","Resource":"*","Condition":%s}""".formatted(action, condition));
    }

    protected static String allowed(String action, String resource) {
        return EnforcementFixtures.statement("Allow", action, resource);
    }

    /** {@link #everything} but AWS KMS where {@code principal}, a service, makes the request. */
    protected String deniedVia(String principal) {
        return deniedWhen("kms:*", """
                {"ForAnyValue:StringEquals":{%s}}""".formatted(equal("aws:CalledVia", principal)));
    }

    /** {@link #allowed(String, String)}, for a request that has {@code values}, each as {@link #equal} gives one. */
    protected static String allowed(String action, String resource, String... values) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"%s","Condition":{"StringEquals":{%s}}}"""
                .formatted(action, resource, String.join(",", values));
    }

    protected static String equal(String conditionKey, String value) {
        return "\"" + conditionKey + "\":\"" + value + "\"";
    }

    /** The policy of a key that leaves it to the IAM policies of {@code accounts} who may use it. */
    protected static String keyPolicy(TestAccount... accounts) {
        return EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Principal":{"AWS":["%s"]},"Action":"kms:*","Resource":"*"}"""
                .formatted(Stream.of(accounts).map(account -> "arn:aws:iam::" + account.id() + ":root")
                        .collect(Collectors.joining("\",\""))));
    }
}
