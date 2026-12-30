package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.DataQualityRuleset;
import io.floci.aws.services.glue.model.EncryptionAtRest;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.GlueServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionCreate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The types against an in-memory Glue, so what a stack leaves is read back from it. */
class GlueSecurityCfnProvisionerTest {

    private static final String CUSTOM_ENTITY_TYPE = "AWS::Glue::CustomEntityType";
    private static final String ENCRYPTION_SETTINGS = "AWS::Glue::DataCatalogEncryptionSettings";
    private static final String RULESET = "AWS::Glue::DataQualityRuleset";
    private static final String SECURITY_CONFIGURATION = "AWS::Glue::SecurityConfiguration";
    private static final String REGION = GlueServiceFixtures.REGION;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private GlueService glue;
    private GlueJsonHandler handler;
    private GlueSecurityCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        glue = GlueServiceFixtures.inMemoryService();
        handler = GlueServiceFixtures.handler(glue);
        provisioner = new GlueSecurityCfnProvisioner(glue, handler);
    }

    @ParameterizedTest
    @CsvSource({CUSTOM_ENTITY_TYPE + ",thing", ENCRYPTION_SETTINGS + ",000000000000", RULESET + ",thing",
            SECURITY_CONFIGURATION + ",thing"})
    void eachHasItsNameOrItsCatalogAsTheIdAndADeleteThatFindsNothingIsDone(String type, String id) {
        String before = held(type);
        StackResource stub = resource(type, "Thing-0123abcd", Map.of("Arn", "arn:aws:stub:::Thing"));
        provisioner.delete(stub, REGION);

        StackResource created = updated(stub, properties(type, "old"));

        assertEquals(id, created.getPhysicalId());
        assertEquals("old", held(type));
        provisioner.completeUpdate(created);
        assertEquals("old", held(type));
        provisioner.delete(created, REGION);
        provisioner.delete(created, REGION);
        assertEquals(before, held(type));
    }

    @ParameterizedTest
    @ValueSource(strings = {CUSTOM_ENTITY_TYPE, ENCRYPTION_SETTINGS, RULESET})
    void anUpdateIsUndoneByItsRollbackAndByNoLaterOne(String type) {
        StackResource created = provisioned(type, "old");

        StackResource updated = updated(created, properties(type, "new"));
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals("new", held(type));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals("old", held(type));
        assertEquals(created.getAttributes(), updated.getAttributes());

        StackResource committed = updated(updated, properties(type, "new"));
        provisioner.completeUpdate(committed);
        provisioner.rollbackUpdate(committed);
        assertEquals("new", held(type));
    }

    /** The catalog has its settings before the stack takes them over. */
    @Test
    void aRollbackPutsBackTheSettingsItFoundAndALaterDeletePutsTheDefaultsBack() {
        provisioned(ENCRYPTION_SETTINGS, "found");

        provisioner.delete(provisioned(ENCRYPTION_SETTINGS, "new"), REGION);
        assertEquals("found", held(ENCRYPTION_SETTINGS));

        StackResource stub = resource(ENCRYPTION_SETTINGS, "Thing-0123abcd", Map.of("Arn", "arn:aws:stub:::Thing"));
        StackResource updated = updated(stub, properties(ENCRYPTION_SETTINGS, "new"));
        assertEquals("new", held(ENCRYPTION_SETTINGS));
        provisioner.rollbackUpdate(updated);
        assertEquals("found", held(ENCRYPTION_SETTINGS));
        assertEquals("Thing-0123abcd", updated.getPhysicalId());

        StackResource committed = provisioned(ENCRYPTION_SETTINGS, "new");
        CfnRollback.commitCreate(committed);
        provisioner.delete(committed, REGION);
        assertEquals("none", held(ENCRYPTION_SETTINGS));
    }

    @Test
    void connectionPasswordsAreEncryptedWithTheKeyOfTheTemplate() {
        provisionCreate(provisioner, ENCRYPTION_SETTINGS, """
                {"CatalogId":"000000000000","DataCatalogEncryptionSettings":{"ConnectionPasswordEncryption":{
                  "ReturnConnectionPasswordEncrypted":true,"KmsKeyId":"alias/passwords"}}}""");

        assertEquals("alias/passwords",
                glue.getDataCatalogEncryptionSettings().getConnectionPasswordEncryption().getAwsKmsKeyId());
        assertEquals("DISABLED",
                glue.getDataCatalogEncryptionSettings().getEncryptionAtRest().getCatalogEncryptionMode());
    }

    @Test
    void aSecurityConfigurationIsReplacedUnderAnotherNameAlone() {
        String old = properties(SECURITY_CONFIGURATION, "old");
        StackResource created = provisionCreate(provisioner, SECURITY_CONFIGURATION, old);

        assertEquals("thing", updated(created, old).getPhysicalId());
        StackResource refused = updated(created, properties(SECURITY_CONFIGURATION, "new"));
        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("custom-named resource requires replacing"),
                refused.getStatusReason());
        assertEquals("old", held(SECURITY_CONFIGURATION));

        StackResource replaced = updated(created, properties(SECURITY_CONFIGURATION, "new").replace("thing", "other"));
        assertEquals("other", replaced.getPhysicalId());
        assertEquals(2, glue.getSecurityConfigurations(REGION).size());
        provisioner.completeUpdate(replaced);
        assertEquals("none", held(SECURITY_CONFIGURATION));
    }

    /** The update deletes the pattern before it makes the new one. */
    @Test
    void aCustomEntityTypeThatCannotBeMadeAgainIsPutBackWithItsTags() {
        StackResource created = provisioned(CUSTOM_ENTITY_TYPE, "old");
        String arn = glue.customEntityTypeArn(REGION, "thing");
        glue.tagResource(arn, Map.of("outside", "kept"), REGION);

        StackResource refused = updated(created, """
                {"Name":"thing","Tags":{"stage":"new"}}""");

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals("old", held(CUSTOM_ENTITY_TYPE));
        assertEquals(Map.of("stage", "old", "outside", "kept"), glue.getTags(arn, REGION));
    }

    @Test
    void aRulesetsTagsFollowTheTemplateAndADroppedDescriptionStays() {
        StackResource created = provisioned(RULESET, "old");
        String arn = glue.dataQualityRulesetArn(REGION, "thing");
        glue.tagResource(arn, Map.of("outside", "kept"), REGION);

        StackResource updated = updated(created, """
                {"Name":"thing","Ruleset":"Rules = [ RowCount > 1 ]","Tags":{"team":"data"}}""");

        DataQualityRuleset ruleset = glue.getDataQualityRuleset("thing", REGION);
        assertEquals("Rules = [ RowCount > 1 ]", ruleset.getRuleset());
        assertEquals("old", ruleset.getDescription());
        assertEquals("days", ruleset.getTargetTable().tableName());
        assertEquals(Map.of("team", "data", "outside", "kept"), glue.getTags(arn, REGION));
        provisioner.rollbackUpdate(updated);
        assertEquals(Map.of("stage", "old", "outside", "kept"), glue.getTags(arn, REGION));
        assertEquals("Rules = [ RowCount > 0 ]", glue.getDataQualityRuleset("thing", REGION).getRuleset());
    }

    @Test
    void aCustomEntityTypeWithoutANameGetsOneThatItKeeps() {
        String unnamed = properties(CUSTOM_ENTITY_TYPE, "old").replace("\"Name\":\"thing\",", "");
        StackResource created = provisionCreate(provisioner, CUSTOM_ENTITY_TYPE, unnamed);
        assertTrue(created.getPhysicalId().matches("my-stack-Thing-[A-Za-z0-9]+"), created.getPhysicalId());

        StackResource updated = provisionUpdate(provisioner, created, unnamed, unnamed.replace("old", "new"));

        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals("new", held(CUSTOM_ENTITY_TYPE));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', textBlock = """
            AWS::Glue::SecurityConfiguration; {"Name":"thing"}; \
            InvalidRequest; Model validation failed (#: required key [EncryptionConfiguration] not found)
            AWS::Glue::DataQualityRuleset; {"Ruleset":"Rules = [ RowCount > 0 ]"}; \
            InvalidRequest; Model validation failed (#: required key [Name] not found)
            AWS::Glue::DataCatalogEncryptionSettings; {"CatalogId":"000000000000","DataCatalogEncryptionSettings":\
            {"EncryptionAtRest":{"CatalogEncryptionMode":"SSE-S3"}}}; \
            InvalidInputException; Unsupported CatalogEncryptionMode: SSE-S3
            AWS::Glue::DataCatalogEncryptionSettings; {"CatalogId":"111111111111","DataCatalogEncryptionSettings":{}}; \
            InvalidInputException; Catalog not found: 111111111111
            """)
    void aTemplateThatCannotBeDeployedMakesNothing(String type, String properties, String code, String message) {
        AwsRefusals.assertRefused(code, message, () -> provisionCreate(provisioner, type, properties));

        assertEquals("none", held(type));
    }

    private static String properties(String type, String stage) {
        String properties = switch (type) {
            case CUSTOM_ENTITY_TYPE -> """
                    {"Name":"thing","RegexString":"%1$s","ContextWords":["id"],"Tags":{"stage":"%1$s"}}""";
            case ENCRYPTION_SETTINGS -> """
                    {"CatalogId":"000000000000","DataCatalogEncryptionSettings":{"EncryptionAtRest":{
                      "CatalogEncryptionMode":"SSE-KMS","SseAwsKmsKeyId":"%1$s"}}}""";
            case RULESET -> """
                    {"Name":"thing","Description":"%1$s","Ruleset":"Rules = [ RowCount > 0 ]",
                     "TargetTable":{"DatabaseName":"db","TableName":"days"},"Tags":{"stage":"%1$s"}}""";
            default -> """
                    {"Name":"thing","EncryptionConfiguration":{"S3Encryptions":[
                      {"S3EncryptionMode":"SSE-KMS","KmsKeyArn":"%1$s"}]}}""";
        };
        return properties.formatted(stage);
    }

    /** What {@link #properties} put into Glue, or {@code none} when the resource isn't there. */
    private String held(String type) {
        return switch (type) {
            case CUSTOM_ENTITY_TYPE -> {
                JsonNode types = MAPPER.valueToTree(GlueSecurityCfnProvisioner.call(handler, "ListCustomEntityTypes",
                        MAPPER.createObjectNode(), REGION));
                yield types.path("CustomEntityTypes").path(0).path("RegexString").stringValue("none");
            }
            case ENCRYPTION_SETTINGS -> {
                EncryptionAtRest atRest = glue.getDataCatalogEncryptionSettings().getEncryptionAtRest();
                yield "DISABLED".equals(atRest.getCatalogEncryptionMode()) ? "none" : atRest.getSseAwsKmsKeyId();
            }
            case RULESET -> glue.listDataQualityRulesets(null, null, null, null, REGION).items().stream()
                    .map(DataQualityRuleset::getDescription).findFirst().orElse("none");
            default -> glue.getSecurityConfigurations(REGION).stream()
                    .filter(configuration -> "thing".equals(configuration.getName()))
                    .map(configuration -> configuration.getEncryptionConfiguration().path("S3Encryption").path(0)
                            .path("KmsKeyArn").stringValue()).findFirst().orElse("none");
        };
    }

    private StackResource provisioned(String type, String stage) {
        return provisionCreate(provisioner, type, properties(type, stage));
    }

    private StackResource updated(StackResource current, String properties) {
        return provisionUpdate(provisioner, current, properties(current.getResourceType(), "old"), properties);
    }
}
