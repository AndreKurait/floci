package io.floci.aws.testing;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The caller in a test of what a service asks for on a customer managed key: a user of an account of its own, who has
 * the permissions it was made with on every resource, and beside them those the test {@link #allow allows}.
 */
public final class KeyCaller implements BeforeEachCallback, AfterEachCallback {

    private final TestAccount account = new TestAccount();
    private final String own;
    private AccessKey user;

    public KeyCaller(String... own) {
        this.own = EnforcementFixtures.statement("Allow", List.of(own), "*");
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        user = account.user(EnforcementFixtures.policyOf(own));
    }

    @Override
    public void afterEach(ExtensionContext context) {
        account.afterEach(context);
    }

    public String account() {
        return account.id();
    }

    public String userName() {
        return user.userName();
    }

    public String userArn() {
        return "arn:aws:iam::" + account() + ":user/" + userName();
    }

    public String accessKeyId() {
        return user.accessKeyId();
    }

    public String secretAccessKey() {
        return user.secretAccessKey();
    }

    /** The Authorization header of a request the user sends to {@code service}, with a placeholder signature. */
    public String auth(String service) {
        return EnforcementFixtures.auth(accessKeyId(), service);
    }

    /** {@link #auth} for the account's root, who may do everything in it. */
    public String rootAuth(String service) {
        return EnforcementFixtures.auth(account(), service);
    }

    /** A client in us-east-1 that calls as the user. */
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C client(B builder) {
        return account.client(builder, user);
    }

    /** A client in us-east-1 that may do everything in the account. */
    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C admin(B builder) {
        return admin(builder, Region.US_EAST_1);
    }

    public <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkClient> C admin(
            B builder, Region region) {
        return account.client(builder, region);
    }

    /** Gives the user {@code statements} in place of those it was given before. */
    public void allow(String... statements) {
        allowAlone(Stream.concat(Stream.of(own), Arrays.stream(statements)).toArray(String[]::new));
    }

    /** {@link #allow}, without the actions of the service the user may otherwise call. */
    public void allowAlone(String... statements) {
        account.setPolicy(user, EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    /** The ARN of a new key of the account in us-east-1. */
    public String key() {
        return key(Region.US_EAST_1);
    }

    public String key(Region region) {
        return admin(KmsClient.builder(), region).createKey().keyMetadata().arn();
    }

    /** A new key that {@code alias} names. */
    public String key(Region region, String alias) {
        String key = key(region);
        admin(KmsClient.builder(), region).createAlias(request -> request.aliasName(alias).targetKeyId(key));
        return key;
    }

    /** Gives the {@code key} in us-east-1 the policy AWS KMS gives one by default, and {@code statements} beside it. */
    public void setKeyPolicy(String key, String... statements) {
        String administers = """
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}"""
                .formatted(account());
        admin(KmsClient.builder()).putKeyPolicy(request -> request.keyId(key).policyName("default")
                .policy(EnforcementFixtures.policyOf(Stream.concat(Stream.of(administers), Arrays.stream(statements))
                        .collect(Collectors.joining(",")))));
    }

    public String disabledKey(Region region) {
        String key = key(region);
        disable(key, region);
        return key;
    }

    /** Disables the {@code key} in us-east-1. */
    public void disable(String key) {
        disable(key, Region.US_EAST_1);
    }

    private void disable(String key, Region region) {
        admin(KmsClient.builder(), region).disableKey(request -> request.keyId(key));
    }

    public String asymmetricKey(Region region) {
        return admin(KmsClient.builder(), region).createKey(request -> request.keySpec(KeySpec.RSA_2048)
                .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
    }

    /** An alias that is not there, a disabled and an asymmetric key of {@code region}, and a key of another Region. */
    public List<String> unusableKeys(Region region) {
        return List.of("alias/none", disabledKey(region), asymmetricKey(region), key(Region.US_WEST_2));
    }

    /** A new role that {@code service} may assume, with {@code statements} as its permissions. */
    public Role role(String service, String... statements) {
        return account.role(EnforcementFixtures.serviceTrust(service),
                EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    /** Gives {@code role} {@code statements} in place of those it had. */
    public void allow(Role role, String... statements) {
        account.setPolicy(role, EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    /** What a refusal says that names the user, {@code action} and {@code key}. */
    public String refusal(String action, String key) {
        return "user/" + userName() + " is not authorized to perform: " + action + " on resource: " + key;
    }

    /** A statement that allows {@code actions} where {@code conditionKey} has a value like one of {@code patterns}. */
    public static String onlyWith(List<String> actions, String conditionKey, String... patterns) {
        String allowed = EnforcementFixtures.statement("Allow", actions, "*");
        return allowed.substring(0, allowed.lastIndexOf('}')) + """
                ,"Condition":{"ForAnyValue:StringLike":{"%s":["%s"]}}}"""
                .formatted(conditionKey, String.join("\",\"", patterns));
    }

    public static String onlyWith(String action, String conditionKey, String... patterns) {
        return onlyWith(List.of(action), conditionKey, patterns);
    }

    /** A statement that denies everything with keys where {@code conditionKey} is not {@code value}. */
    public static String unless(String conditionKey, String value) {
        return """
                {"Effect":"Deny","Action":"kms:*","Resource":"*","Condition":{"StringNotEquals":{"%s":"%s"}}}"""
                .formatted(conditionKey, value);
    }
}
