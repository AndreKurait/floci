package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfigdata.AppConfigDataClient;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.services.appconfig.AppConfigKeyFixture.assertRelayed;
import static io.floci.aws.services.appconfig.AppConfigKeyFixture.poll;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AppConfig encrypts and decrypts configuration data with a customer managed key as the caller, whose policies have to
 * allow it on the key, with the encryption context of the version or the deployment.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AppConfigKeyIamIntegrationTest {

    private static final String APPCONFIG = statement("Allow", "appconfig:*", "*");
    private static final String VERSION = "kms:EncryptionContext:aws:appconfig:hostedconfigurationversion:arn";
    private static final String DEPLOYMENT = "kms:EncryptionContext:aws:appconfig:deployment:arn";
    private static final String GENERATE = "kms:GenerateDataKey";
    private static final String DECRYPT = "kms:Decrypt";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    private AppConfigKeyFixture appconfig;
    private String key;

    @BeforeEach
    void open() {
        appconfig = new AppConfigKeyFixture();
        key = appconfig.key();
    }

    @AfterEach
    void close() {
        appconfig.close();
    }

    // Catches: a version written or read under a key by a caller without a permission on it, or with one for another
    // version's encryption context.
    @Test
    void aVersionUnderAKeyIsWrittenAndReadByACallerWhoMayUseTheKeyForIt() {
        appconfig.setProfileKey(key);
        refused(user(APPCONFIG), GENERATE, key, caller -> appconfig.write(caller, "refused"));

        User writer = user(APPCONFIG, on(key, GENERATE, Map.of(VERSION, appconfig.versionArn(1))));
        try (AppConfigClient caller = control(writer)) {
            assertEquals(List.of(1, key), List.of(appconfig.write(caller, "one").versionNumber(),
                    appconfig.versions().getFirst().kmsKeyArn()));
        }
        refused(writer, GENERATE, key, caller -> appconfig.write(caller, "refused"));
        assertEquals(2, appconfig.write(appconfig.control, "two").versionNumber());

        refused(writer, DECRYPT, key, caller -> appconfig.read(caller, 1));
        User reader = user(APPCONFIG, on(key, DECRYPT, Map.of(VERSION, appconfig.versionArn(1))));
        try (AppConfigClient caller = control(reader)) {
            assertEquals("one", appconfig.read(caller, 1));
        }
        refused(reader, DECRYPT, key, caller -> appconfig.read(caller, 2));
    }

    // Catches: a permission on a condition key whose value for AppConfig AWS doesn't document, read as if it held.
    @Test
    void aPermissionThatNeedsTheServicesNameAtTheKeyIsNotTakenAsGiven() {
        appconfig.setProfileKey(key);
        refused(user(APPCONFIG, on(key, GENERATE, Map.of("kms:ViaService", "appconfig.us-east-1.amazonaws.com"))),
                GENERATE, key, caller -> appconfig.write(caller, "refused"));
        assertEquals(List.of(), appconfig.versions());
    }

    // Catches: a deployment by a caller who may not decrypt the version, or not encrypt this deployment's data.
    @Test
    void aDeploymentDecryptsTheVersionAndEncryptsItsOwnDataAsTheCaller() {
        appconfig.setProfileKey(key);
        appconfig.write(appconfig.control, "one");
        String own = appconfig.key();
        String decrypts = on(key, DECRYPT, Map.of(VERSION, appconfig.versionArn(1)));

        refused(user(APPCONFIG, on(own, "kms:*", Map.of())), DECRYPT, key, caller -> appconfig.deploy(caller, 1, own));
        refused(user(APPCONFIG, decrypts), GENERATE, own, caller -> appconfig.deploy(caller, 1, own));
        assertEquals(0, appconfig.deployments());

        User deployer = user(APPCONFIG, decrypts, on(own, GENERATE, Map.of(DEPLOYMENT, appconfig.deploymentArn(1))));
        try (AppConfigClient caller = control(deployer)) {
            assertEquals(1, appconfig.deploy(caller, 1, own).deploymentNumber());
        }
        refused(deployer, GENERATE, own, caller -> appconfig.deploy(caller, 1, own));
        assertEquals(2, appconfig.deploy(appconfig.control, 1, own).deploymentNumber());
    }

    // Catches: a deployed configuration served to a caller who may not decrypt it, or a refused poll that spends the
    // token.
    @Test
    void aDeployedConfigurationIsReadByACallerWhoMayDecryptIt() {
        appconfig.write(appconfig.control, "one");
        appconfig.deploy(appconfig.control, 1, key);
        User reader = user(APPCONFIG);
        try (AppConfigDataClient data = AwsTestClients.create(AppConfigDataClient.builder(), reader.accessKey(),
                AppConfigKeyFixture.REGION)) {
            String token = appconfig.session(data);
            assertRelayed(reader.refusal(DECRYPT, key), "AccessDeniedException", () -> poll(data, token));
            refused(reader, DECRYPT, key, appconfig::deployed);

            allow(reader, APPCONFIG, on(key, DECRYPT, Map.of(DEPLOYMENT, appconfig.deploymentArn(1))));
            assertEquals("one", poll(data, token));
        }
        try (AppConfigClient caller = control(reader)) {
            assertEquals("one", appconfig.deployed(caller));
        }
    }

    private void refused(User user, String action, String keyArn, Consumer<AppConfigClient> call) {
        try (AppConfigClient caller = control(user)) {
            assertRelayed(user.refusal(action, keyArn), "AccessDeniedException", () -> call.accept(caller));
        }
    }

    private static AppConfigClient control(User user) {
        return AwsTestClients.create(AppConfigClient.builder(), user.accessKey(), AppConfigKeyFixture.REGION);
    }

    private User user(String... statements) {
        String name = uniqueName("appconfig-key");
        String accessKey = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(appconfig.account, "iam"),
                name).accessKeyId();
        User user = new User(name, accessKey, "arn:aws:iam::" + appconfig.account + ":user/" + name);
        allow(user, statements);
        return user;
    }

    private void allow(User user, String... statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(appconfig.account, "iam"), user.name(), "run",
                policyOf(String.join(",", statements)));
    }

    private static String on(String resource, String action, Map<String, String> equal) {
        ObjectNode statement = JsonNodeFactory.instance.objectNode().put("Effect", "Allow").put("Action", action)
                .put("Resource", resource);
        if (!equal.isEmpty()) {
            ObjectNode values = statement.putObject("Condition").putObject("StringEquals");
            equal.forEach(values::put);
        }
        return statement.toString();
    }

    private record User(String name, String accessKey, String arn) {

        String refusal(String action, String keyArn) {
            return "User: " + arn + " is not authorized to perform: " + action + " on resource: " + keyArn
                    + " because no identity-based policy allows the " + action + " action";
        }
    }
}
