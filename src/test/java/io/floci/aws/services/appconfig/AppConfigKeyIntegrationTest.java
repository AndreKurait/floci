package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.model.BadRequestException;
import software.amazon.awssdk.services.appconfig.model.HostedConfigurationVersionSummary;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.Arrays;
import java.util.List;

import static io.floci.aws.services.appconfig.AppConfigKeyFixture.assertRelayed;
import static io.floci.aws.services.appconfig.AppConfigKeyFixture.poll;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The customer managed keys of hosted versions and of deployments, whoever asks: what AWS KMS refuses itself. */
@QuarkusTest
class AppConfigKeyIntegrationTest {

    private AppConfigKeyFixture appconfig;

    @BeforeEach
    void open() {
        appconfig = new AppConfigKeyFixture();
    }

    @AfterEach
    void close() {
        appconfig.close();
    }

    // Catches: a version read with the key its profile, or its alias, names today and not with the one that wrote it.
    @Test
    void aVersionKeepsTheKeyItsProfileNamedWhenItWasWritten() {
        String first = appconfig.key();
        String second = appconfig.key();
        String alias = "alias/" + EnforcementFixtures.uniqueName("settings");
        String aliasArn = first.substring(0, first.lastIndexOf(":key/") + 1) + alias;
        appconfig.kms.createAlias(request -> request.aliasName(alias).targetKeyId(first));

        appconfig.setProfileKey(alias);
        assertEquals(aliasArn, appconfig.write(appconfig.control, "one").kmsKeyArn());
        appconfig.kms.updateAlias(request -> request.aliasName(alias).targetKeyId(second));
        assertEquals(aliasArn, appconfig.write(appconfig.control, "two").kmsKeyArn());
        appconfig.setProfileKey(second.substring(second.lastIndexOf('/') + 1));
        assertEquals(second, appconfig.write(appconfig.control, "three").kmsKeyArn());
        appconfig.setProfileKey("");
        assertNull(appconfig.write(appconfig.control, "four").kmsKeyArn());
        assertEquals(Arrays.asList(aliasArn, aliasArn, second, null),
                appconfig.versions().stream().map(HostedConfigurationVersionSummary::kmsKeyArn).toList());

        appconfig.kms.disableKey(request -> request.keyId(first));
        assertRelayed(first + " is disabled.", "DisabledException", () -> appconfig.read(appconfig.control, 1));
        assertEquals(List.of("two", "three", "four"), List.of(appconfig.read(appconfig.control, 2),
                appconfig.read(appconfig.control, 3), appconfig.read(appconfig.control, 4)));
        appconfig.kms.enableKey(request -> request.keyId(first));
        assertEquals("one", appconfig.read(appconfig.control, 1));
    }

    // Catches: a version or a deployment stored, or its number used up, under a key that could encrypt nothing.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "RSA | InvalidKeyUsageException | You cannot generate a data key with an asymmetric CMK",
            "HMAC | InvalidKeyUsageException | "
                    + "%s key usage is GENERATE_VERIFY_MAC which is not valid for GenerateDataKey.",
            "missing | NotFoundException | Key '%s' does not exist",
            "missing alias | NotFoundException | Alias %s is not found.",
            "another Region | NotFoundException | Invalid arn eu-west-1",
            "disabled | DisabledException | %s is disabled.",
            "deleted | KMSInvalidStateException | %s is pending deletion."})
    void aKeyThatEncryptsNothingIsRefusedForAVersionAndForADeployment(String kind, String code, String message) {
        String usable = appconfig.key();
        String key = switch (kind) {
            case "RSA" -> appconfig.kms.createKey(request -> request.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            case "HMAC" -> appconfig.kms.createKey(request -> request.keySpec(KeySpec.HMAC_256)
                    .keyUsage(KeyUsageType.GENERATE_VERIFY_MAC)).keyMetadata().arn();
            case "missing" -> usable.substring(0, usable.lastIndexOf('/') + 1) + "11111111-2222-3333-4444-555555555555";
            case "missing alias" -> usable.substring(0, usable.lastIndexOf(":key/") + 1) + "alias/later";
            case "another Region" -> keyOf(Region.EU_WEST_1);
            default -> appconfig.key();
        };
        if ("disabled".equals(kind)) {
            appconfig.kms.disableKey(request -> request.keyId(key));
        } else if ("deleted".equals(kind)) {
            appconfig.kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
        }

        appconfig.setProfileKey(key);
        assertRelayed(message.formatted(key), code, () -> appconfig.write(appconfig.control, "refused"));
        assertEquals(List.of(), appconfig.versions());
        appconfig.setProfileKey("");
        assertEquals(1, appconfig.write(appconfig.control, "plain").versionNumber());

        assertRelayed(message.formatted(key), code, () -> appconfig.deploy(appconfig.control, 1, key));
        assertEquals(0, appconfig.deployments());
        assertEquals(1, appconfig.deploy(appconfig.control, 1, usable).deploymentNumber());
    }

    // Catches: a version under a key deployed without one, and an answer without the key the deployment names, or with
    // what Floci keeps of it.
    @Test
    void aVersionUnderAKeyIsDeployedUnderTheKeyTheDeploymentNames() {
        appconfig.setProfileKey(appconfig.key());
        appconfig.write(appconfig.control, "one");
        BadRequestException without = assertThrows(BadRequestException.class,
                () -> appconfig.deploy(appconfig.control, 1, null));
        assertEquals("KmsKeyIdentifier required when deploying a hosted configuration version that is encrypted with a "
                + "customer managed key (CMK)", without.awsErrorDetails().errorMessage());
        assertEquals(0, appconfig.deployments());

        String key = appconfig.key();
        String alias = "alias/" + EnforcementFixtures.uniqueName("deployed");
        String aliasArn = key.substring(0, key.lastIndexOf(":key/") + 1) + alias;
        appconfig.kms.createAlias(request -> request.aliasName(alias).targetKeyId(key));
        StartDeploymentResponse started = appconfig.deploy(appconfig.control, 1, alias);
        assertEquals(List.of(1, alias, aliasArn),
                List.of(started.deploymentNumber(), started.kmsKeyIdentifier(), started.kmsKeyArn()));
        String deployment = "/applications/" + appconfig.application + "/environments/" + appconfig.environment
                + "/deployments/1";
        String root = auth(appconfig.account, "appconfig");
        given().header("Authorization", root).get(deployment).then().statusCode(200)
                .body("KmsKeyIdentifier", equalTo(alias)).body("KmsKeyArn", equalTo(aliasArn))
                .body("$", not(hasKey("dataKeyArn")));
        given().header("Authorization", root).header("Allow-Revert", true).delete(deployment).then().statusCode(202)
                .body("State", equalTo("REVERTED")).body("KmsKeyArn", equalTo(aliasArn))
                .body("$", not(hasKey("dataKeyArn")));

        appconfig.setProfileKey("");
        appconfig.write(appconfig.control, "two");
        StartDeploymentResponse unkeyed = appconfig.deploy(appconfig.control, 2, null);
        assertNull(unkeyed.kmsKeyArn());
        assertNull(unkeyed.kmsKeyIdentifier());
    }

    // Catches: a configuration served while the key of its deployment decrypts nothing, a token a refused poll spends,
    // and a deployment put back that is read with the key of the one it takes over from.
    @Test
    void whatADeploymentServesIsReadWithTheDeploymentsKey() {
        String key = appconfig.key();
        appconfig.write(appconfig.control, "one");
        appconfig.write(appconfig.control, "two");
        appconfig.deploy(appconfig.control, 1, null);
        appconfig.deploy(appconfig.control, 2, key);
        String token = appconfig.session(appconfig.data);

        appconfig.kms.disableKey(request -> request.keyId(key));
        assertRelayed(key + " is disabled.", "DisabledException", () -> poll(appconfig.data, token));
        assertRelayed(key + " is disabled.", "DisabledException", () -> appconfig.deployed(appconfig.control));
        appconfig.kms.enableKey(request -> request.keyId(key));
        assertEquals("two", poll(appconfig.data, token));
        assertEquals("two", appconfig.deployed(appconfig.control));

        appconfig.kms.disableKey(request -> request.keyId(key));
        appconfig.control.stopDeployment(request -> request.applicationId(appconfig.application)
                .environmentId(appconfig.environment).deploymentNumber(2).allowRevert(true));
        assertEquals("one", poll(appconfig.data, appconfig.session(appconfig.data)));
        assertEquals("one", appconfig.deployed(appconfig.control));
    }

    // Catches: a key taken for a configuration AppConfig doesn't store.
    @Test
    void aProfileOfAnotherSourceTakesNoKey() {
        String refusal = "KmsKeyIdentifier applies only to AppConfig hosted configuration data. For non-hosted "
                + "configuration sources, configure encryption in the corresponding service.";
        assertEquals(refusal, assertThrows(BadRequestException.class, () -> pipelineProfile("alias/settings"))
                .awsErrorDetails().errorMessage());
        String pipeline = pipelineProfile(null);
        assertEquals(refusal, assertThrows(BadRequestException.class, () ->
                appconfig.control.updateConfigurationProfile(request -> request.applicationId(appconfig.application)
                        .configurationProfileId(pipeline).kmsKeyIdentifier("alias/settings")))
                .awsErrorDetails().errorMessage());
        assertNull(appconfig.control.getConfigurationProfile(request -> request.applicationId(appconfig.application)
                .configurationProfileId(pipeline)).kmsKeyArn());
    }

    private String pipelineProfile(String key) {
        return appconfig.control.createConfigurationProfile(request -> request.applicationId(appconfig.application)
                .name("pipeline").locationUri("codepipeline://settings").kmsKeyIdentifier(key)).id();
    }

    private String keyOf(Region region) {
        try (KmsClient there = AwsTestClients.create(KmsClient.builder(), appconfig.account, region)) {
            return there.createKey().keyMetadata().arn();
        }
    }
}
