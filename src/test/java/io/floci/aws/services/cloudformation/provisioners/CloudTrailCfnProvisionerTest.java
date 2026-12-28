package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudtrail.TrailBucketAccess;
import io.floci.aws.services.cloudtrail.TrailLogGroupAccess;
import io.floci.aws.services.cloudtrail.model.AggregationConfiguration;
import io.floci.aws.services.cloudtrail.model.EventSelector;
import io.floci.aws.services.cloudtrail.model.InsightSelector;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.services.iam.IamService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CloudTrailCfnProvisionerTest {

    private final CloudTrailService trailService = mock(CloudTrailService.class);
    private final CloudTrailCfnProvisioner provisioner = new CloudTrailCfnProvisioner(trailService);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void createsTrailAppliesBasicSelectorsAndStartsLoggingWhenRequested() {
        Trail created = trail("audit-trail", "arn:aws:cloudtrail:us-east-1:111122223333:trail/audit-trail");
        when(trailService.createTrail(eq("us-east-1"), eq("audit-trail"), eq("dest-bucket"),
                eq((String) null), eq((String) null), eq(true), eq(false), eq(false), eq(false),
                eq(Map.of()), isNull(), isNull(), isNull()))
                .thenReturn(created);
        when(trailService.putEventSelectors(eq("us-east-1"), eq("audit-trail"), anyList()))
                .thenReturn(List.of());

        ObjectNode props = mapper.createObjectNode()
                .put("TrailName", "audit-trail")
                .put("S3BucketName", "dest-bucket")
                .put("IsLogging", true);
        props.set("EventSelectors", mapper.createArrayNode().add(mapper.createObjectNode()
                .put("ReadWriteType", "All")));
        StackResource resource = resource();

        provisioner.provision(resource, props, context());

        ArgumentCaptor<List<EventSelector>> selectorsCaptor = ArgumentCaptor.forClass(List.class);
        verify(trailService).putEventSelectors(eq("us-east-1"), eq("audit-trail"), selectorsCaptor.capture());
        assertEquals(1, selectorsCaptor.getValue().size());
        assertEquals("All", selectorsCaptor.getValue().get(0).readWriteType());
        verify(trailService).startLogging("us-east-1", "audit-trail");
        assertEquals(created.trailArn(), resource.getPhysicalId());
        assertEquals(created.trailArn(), resource.getAttributes().get("Arn"));
    }

    @Test
    void updateUsesExistingPhysicalIdAndSkipsSelectorsWhenAbsent() {
        Trail updated = trail("audit-trail", "arn:aws:cloudtrail:us-east-1:111122223333:trail/audit-trail");
        when(trailService.updateTrail(eq("us-east-1"),
                eq("arn:aws:cloudtrail:us-east-1:111122223333:trail/audit-trail"),
                eq("dest-bucket"), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(updated);

        ObjectNode props = mapper.createObjectNode()
                .put("TrailName", "audit-trail")
                .put("S3BucketName", "dest-bucket");
        StackResource resource = resource();
        resource.setPhysicalId("arn:aws:cloudtrail:us-east-1:111122223333:trail/audit-trail");

        provisioner.provision(resource, props, context());

        verify(trailService, never()).putEventSelectors(anyString(), anyString(), anyList());
        verify(trailService, never()).putAdvancedEventSelectors(anyString(), anyString(), anyList());
        verify(trailService, never()).startLogging(anyString(), anyString());
        assertEquals(updated.trailArn(), resource.getPhysicalId());
    }

    @Test
    void bothBasicAndAdvancedSelectorsAreRejected() {
        Trail created = trail("audit-trail", "arn:aws:cloudtrail:us-east-1:111122223333:trail/audit-trail");
        when(trailService.createTrail(eq("us-east-1"), eq("audit-trail"), eq("dest-bucket"),
                any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any(), any(), any(), any()))
                .thenReturn(created);

        ObjectNode props = mapper.createObjectNode()
                .put("TrailName", "audit-trail")
                .put("S3BucketName", "dest-bucket");
        props.set("EventSelectors", mapper.createArrayNode().add(mapper.createObjectNode()
                .put("ReadWriteType", "All")));
        props.set("AdvancedEventSelectors", mapper.createArrayNode().add(mapper.createObjectNode()
                .put("Name", "x")
                .set("FieldSelectors", mapper.createArrayNode().add(mapper.createObjectNode()
                        .put("Field", "eventCategory")
                        .set("Equals", mapper.createArrayNode().add("Data"))))));
        StackResource resource = resource();

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props, context()));
        assertEquals(created.trailArn(), resource.getPhysicalId(),
                "physicalId must be recorded right after createTrail succeeds, "
                        + "before selector validation can fail and leak the created trail");
    }

    @Test
    void updateStopsLoggingWhenIsLoggingExplicitlyFalse() {
        Trail updated = trail("audit-trail", "arn:aws:cloudtrail:us-east-1:111122223333:trail/audit-trail");
        when(trailService.updateTrail(eq("us-east-1"),
                eq("arn:aws:cloudtrail:us-east-1:111122223333:trail/audit-trail"),
                eq("dest-bucket"), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(updated);

        ObjectNode props = mapper.createObjectNode()
                .put("TrailName", "audit-trail")
                .put("S3BucketName", "dest-bucket")
                .put("IsLogging", false);
        when(trailService.getTrailStatus("us-east-1", updated.trailArn()))
                .thenReturn(new CloudTrailService.TrailStatus(true, 1L, null),
                        new CloudTrailService.TrailStatus(false, 1L, 2L));
        StackResource resource = resource();
        resource.setPhysicalId(updated.trailArn());

        provisioner.provision(resource, props, context());

        verify(trailService).stopLogging("us-east-1", updated.trailArn());
        verify(trailService, never()).startLogging(anyString(), anyString());

        // A trail that is stopped already gets no request for it.
        provisioner.provision(resource, props, context());
        verify(trailService).stopLogging("us-east-1", updated.trailArn());
    }

    @Test
    void deleteRemovesExistingTrailAndIsIdempotentWhenMissing() {
        when(trailService.describeTrails(eq("us-east-1"), eq(List.of("trail-arn"))))
                .thenReturn(List.of(trail("audit-trail", "trail-arn")));

        provisioner.delete("AWS::CloudTrail::Trail", "trail-arn", "us-east-1");

        verify(trailService).deleteTrail("us-east-1", "trail-arn");
    }

    @Test
    void deleteIsNoOpWhenTrailAlreadyGone() {
        when(trailService.describeTrails(eq("us-east-1"), eq(List.of("missing-arn"))))
                .thenReturn(List.of());

        provisioner.delete("AWS::CloudTrail::Trail", "missing-arn", "us-east-1");

        verify(trailService, never()).deleteTrail(anyString(), anyString());
    }

    private Trail trail(String name, String arn) {
        return new Trail(name, arn, "dest-bucket", null, null, true, false,
                "us-east-1", false, false, false, false);
    }

    private ProvisionContext context() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "111122223333", "stack");
    }

    private StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("AuditTrail");
        resource.setResourceType("AWS::CloudTrail::Trail");
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    // --- dropped S3KeyPrefix, against a real in-memory CloudTrailService ---

    private static final String WITH_PREFIX = """
            {"TrailName":"audit","S3BucketName":"dest-bucket","SnsTopicName":"topic-1","S3KeyPrefix":"orig/"}
            """;
    private static final String WITHOUT_PREFIX = """
            {"TrailName":"audit","S3BucketName":"dest-bucket","SnsTopicName":"topic-1"}
            """;

    private CloudTrailService realTrails() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenReturn(AccountAwareStorageBackend.inMemory("111122223333"));
        return new CloudTrailService(storageFactory, new RegionResolver("us-east-1", "111122223333"),
                mock(IamService.class), JacksonConfig.jsonMapper(), mock(TrailBucketAccess.class),
                mock(TrailLogGroupAccess.class));
    }

    private StackResource deployTrail(CloudTrailService real, String properties) throws Exception {
        StackResource r = resource();
        new CloudTrailCfnProvisioner(real).provision(r, mapper.readTree(properties), context());
        return r;
    }

    private void updateTrail(CloudTrailService real, StackResource r, String previous, String current)
            throws Exception {
        new CloudTrailCfnProvisioner(real).provision(r, mapper.readTree(current),
                ProvisionContexts.update("us-east-1", "111122223333", "stack",
                        r.getPhysicalId(), previous));
    }

    @Test
    void s3KeyPrefixDroppedFromTheTemplateIsClearedOnUpdate() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_PREFIX);
        assertEquals("orig/", real.getTrail("us-east-1", "audit").s3KeyPrefix());

        updateTrail(real, r, WITH_PREFIX, WITHOUT_PREFIX);

        assertNull(real.getTrail("us-east-1", "audit").s3KeyPrefix());
    }

    @Test
    void changedS3KeyPrefixStillApplies() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_PREFIX);

        updateTrail(real, r, WITH_PREFIX, WITH_PREFIX.replace("orig/", "changed/"));

        assertEquals("changed/", real.getTrail("us-east-1", "audit").s3KeyPrefix());
    }

    @Test
    void emptyS3KeyPrefixIsStoredAsGivenAndALaterDropClearsIt() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_PREFIX);
        String empty = WITH_PREFIX.replace("\"orig/\"", "\"\"");

        updateTrail(real, r, WITH_PREFIX, empty);
        assertEquals("", real.getTrail("us-east-1", "audit").s3KeyPrefix());

        updateTrail(real, r, empty, WITHOUT_PREFIX);
        assertNull(real.getTrail("us-east-1", "audit").s3KeyPrefix());
    }

    @Test
    void s3KeyPrefixSetOutsideTheStackSurvivesAnUpdateThatNeverDeclaredIt() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITHOUT_PREFIX);
        real.updateTrail("us-east-1", "audit", null, "outside/", null, null, null, null, null);

        updateTrail(real, r, WITHOUT_PREFIX, WITHOUT_PREFIX.replace("dest-bucket", "other-bucket"));

        Trail stored = real.getTrail("us-east-1", "audit");
        assertEquals("outside/", stored.s3KeyPrefix());
        assertEquals("other-bucket", stored.s3BucketName());
    }

    @Test
    void droppingTheS3KeyPrefixKeepsTheBucketAndTheTopic() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_PREFIX);
        String topicBefore = real.getTrail("us-east-1", "audit").snsTopicArn();
        assertNotNull(topicBefore);

        updateTrail(real, r, WITH_PREFIX, WITHOUT_PREFIX);

        Trail stored = real.getTrail("us-east-1", "audit");
        assertEquals("dest-bucket", stored.s3BucketName());
        assertEquals(topicBefore, stored.snsTopicArn());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRollbackLeavesATrailThatWasStartedOrStoppedSinceTheUpdate(boolean started) throws Exception {
        CloudTrailService real = realTrails();
        String template = WITH_PREFIX.replace("{", "{\"IsLogging\":" + !started + ",");
        StackResource r = deployTrail(real, template);
        updateTrail(real, r, template, template.replace("orig/", "changed/"));
        if (started) {
            real.startLogging("us-east-1", "audit");
        } else {
            real.stopLogging("us-east-1", "audit");
        }

        assertTrue(new CloudTrailCfnProvisioner(real).rollbackUpdate(r));

        assertEquals("orig/", real.getTrail("us-east-1", "audit").s3KeyPrefix());
        assertEquals(started, real.getTrailStatus("us-east-1", "audit").logging());
    }

    // --- another TrailName ---

    private static final String LOGGING_AUDIT = """
            {"TrailName":"audit","S3BucketName":"dest-bucket","IsLogging":true,
             "EventSelectors":[{"ReadWriteType":"ReadOnly","IncludeManagementEvents":false}],
             "InsightSelectors":[{"InsightType":"ApiCallRateInsight"}]}
            """;
    private static final String LOGGING_OTHER = LOGGING_AUDIT.replace("audit", "other");

    private StackResource renamed(CloudTrailService real, String previous, String current) throws Exception {
        StackResource r = deployTrail(real, LOGGING_AUDIT);
        return ProvisionContexts.provisionUpdate(new CloudTrailCfnProvisioner(real), r, mapper.readTree(current),
                ProvisionContexts.update("us-east-1", "111122223333", "stack", r.getPhysicalId(), previous));
    }

    private static boolean exists(CloudTrailService real, String name) {
        return !real.describeTrails("us-east-1", List.of(name)).isEmpty();
    }

    /** Also where the last template named the other trail already and the stack still has the first one. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherNameMakesAnotherTrailWithEverySettingAndTheFirstGoesAtTheEnd(boolean changed) throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = renamed(real, changed ? LOGGING_AUDIT : LOGGING_OTHER, LOGGING_OTHER);

        assertEquals("arn:aws:cloudtrail:us-east-1:111122223333:trail/other", r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Arn"));
        assertEquals("ReadOnly", real.getEventSelectors("us-east-1", "other").getFirst().readWriteType());
        assertEquals("ApiCallRateInsight", real.getInsightSelectors("us-east-1", "other").getFirst().insightType());
        assertTrue(real.getTrailStatus("us-east-1", "other").logging());
        assertTrue(real.getTrailStatus("us-east-1", "audit").logging());

        assertTrue(new CloudTrailCfnProvisioner(real).completeUpdate(r).complete());
        assertFalse(exists(real, "audit"));
        assertTrue(exists(real, "other"));
    }

    @Test
    void theRollbackOfAnotherNameDeletesTheNewTrailAndKeepsTheFirst() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = renamed(real, LOGGING_AUDIT, LOGGING_OTHER);

        assertTrue(new CloudTrailCfnProvisioner(real).rollbackUpdate(r));

        assertFalse(exists(real, "other"));
        assertTrue(real.getTrailStatus("us-east-1", "audit").logging());
        assertEquals("arn:aws:cloudtrail:us-east-1:111122223333:trail/audit", r.getPhysicalId());
        assertEquals(r.getPhysicalId(), r.getAttributes().get("Arn"));
    }

    @Test
    void aReplacementThatFailsAfterItsCreateLeavesNoTrailBehind() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, LOGGING_AUDIT);

        assertThrows(AwsException.class, () -> updateTrail(real, r, LOGGING_AUDIT, LOGGING_OTHER.replaceFirst("[{]",
                "{\"AdvancedEventSelectors\":[{\"FieldSelectors\":[{\"Field\":\"eventCategory\","
                        + "\"Equals\":[\"Data\"]}]}],")));

        assertFalse(exists(real, "other"));
        assertTrue(exists(real, "audit"));
    }

    @Test
    void aNameThatIsTakenIsRefusedAndItsTrailStays() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, LOGGING_AUDIT);
        real.createTrail("us-east-1", "other", "their-bucket", null, null, true, false, false, false);

        AwsException refused = assertThrows(AwsException.class,
                () -> updateTrail(real, r, LOGGING_AUDIT, LOGGING_OTHER));

        assertEquals("TrailAlreadyExistsException", refused.getErrorCode());
        assertEquals("their-bucket", real.getTrail("us-east-1", "other").s3BucketName());
        assertTrue(exists(real, "audit"));
    }

    @Test
    void refAndTheResponsesOfCloudFormationGiveTheName() {
        String arn = "arn:aws:cloudtrail:us-east-1:111122223333:trail/audit";
        assertEquals("audit", provisioner.referenceValue(arn));
        assertEquals("audit", provisioner.publicPhysicalId(arn));
        assertNull(provisioner.publicPhysicalId(null));
    }

    // --- dropped EnableLogFileValidation and EventSelectors ---

    private static final String WITH_VALIDATION = """
            {"TrailName":"audit","S3BucketName":"dest-bucket","EnableLogFileValidation":true}
            """;
    private static final String WITHOUT_VALIDATION = """
            {"TrailName":"audit","S3BucketName":"dest-bucket"}
            """;
    private static final String WITH_SELECTORS = """
            {"TrailName":"audit","S3BucketName":"dest-bucket",
             "EventSelectors":[{"ReadWriteType":"ReadOnly","IncludeManagementEvents":false}]}
            """;

    @Test
    void enableLogFileValidationDroppedFromTheTemplateGoesBackToFalse() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_VALIDATION);
        assertTrue(real.getTrail("us-east-1", "audit").logFileValidationEnabled());

        updateTrail(real, r, WITH_VALIDATION, WITHOUT_VALIDATION);

        assertFalse(real.getTrail("us-east-1", "audit").logFileValidationEnabled());
    }

    @Test
    void changedEnableLogFileValidationStillApplies() throws Exception {
        CloudTrailService real = realTrails();
        String off = WITH_VALIDATION.replace("true", "false");
        StackResource r = deployTrail(real, off);

        updateTrail(real, r, off, WITH_VALIDATION);

        assertTrue(real.getTrail("us-east-1", "audit").logFileValidationEnabled());
    }

    @Test
    void enableLogFileValidationSetOutsideTheStackSurvivesAnUpdateThatNeverDeclaredIt() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITHOUT_VALIDATION);
        real.updateTrail("us-east-1", "audit", null, null, null, null, null, true, null);

        updateTrail(real, r, WITHOUT_VALIDATION, WITHOUT_VALIDATION.replace("dest-bucket", "other-bucket"));

        Trail stored = real.getTrail("us-east-1", "audit");
        assertTrue(stored.logFileValidationEnabled());
        assertEquals("other-bucket", stored.s3BucketName());
    }

    @Test
    void eventSelectorsDroppedFromTheTemplateGoBackToTheDefault() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_SELECTORS);
        assertEquals(1, real.getEventSelectors("us-east-1", "audit").size());
        assertTrue(real.getTrail("us-east-1", "audit").hasCustomEventSelectors());

        updateTrail(real, r, WITH_SELECTORS, WITHOUT_VALIDATION);

        assertTrue(real.getEventSelectors("us-east-1", "audit").isEmpty());
        assertFalse(real.getTrail("us-east-1", "audit").hasCustomEventSelectors());
    }

    @Test
    void changedEventSelectorsStillApply() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_SELECTORS);

        updateTrail(real, r, WITH_SELECTORS, WITH_SELECTORS.replace("ReadOnly", "WriteOnly"));

        List<EventSelector> stored = real.getEventSelectors("us-east-1", "audit");
        assertEquals(1, stored.size());
        assertEquals("WriteOnly", stored.get(0).readWriteType());
    }

    @Test
    void eventSelectorsPutOutsideTheStackSurviveAnUpdateThatNeverDeclaredThem() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITHOUT_VALIDATION);
        real.putEventSelectors("us-east-1", "audit",
                List.of(new EventSelector("ReadOnly", true, List.of(), List.of())));

        updateTrail(real, r, WITHOUT_VALIDATION, WITHOUT_VALIDATION.replace("dest-bucket", "other-bucket"));

        assertEquals(1, real.getEventSelectors("us-east-1", "audit").size());
        assertTrue(real.getTrail("us-east-1", "audit").hasCustomEventSelectors());
    }

    // --- Insights and the aggregation of events ---

    private static final String WITH_INSIGHTS = WITHOUT_VALIDATION.stripTrailing().replaceFirst("}$", """
            , "InsightSelectors": [{"InsightType": "ApiCallRateInsight", "EventCategories": ["Data"]}],
            "AggregationConfigurations": [{"EventCategory": "Data", "Templates": ["API_ACTIVITY"]}]}""");

    @Test
    void insightsAndAggregationAreGivenChangedAndTakenAway() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_INSIGHTS);
        assertEquals(List.of(new InsightSelector("ApiCallRateInsight", List.of("Data"))),
                real.getInsightSelectors("us-east-1", "audit"));
        assertEquals(List.of(new AggregationConfiguration("Data", List.of("API_ACTIVITY"))),
                real.getAggregationConfigurations("us-east-1", "audit"));

        String changed = WITH_INSIGHTS.replace("ApiCallRateInsight", "ApiErrorRateInsight")
                .replace("API_ACTIVITY", "USER_ACTIONS");
        updateTrail(real, r, WITH_INSIGHTS, changed);
        assertEquals("ApiErrorRateInsight", real.getInsightSelectors("us-east-1", "audit").getFirst().insightType());
        assertEquals(List.of("USER_ACTIONS"),
                real.getAggregationConfigurations("us-east-1", "audit").getFirst().templates());

        updateTrail(real, r, changed, WITHOUT_VALIDATION);
        assertEquals(List.of(), real.getInsightSelectors("us-east-1", "audit"));
        assertEquals(List.of(), real.getAggregationConfigurations("us-east-1", "audit"));
        assertFalse(real.getTrail("us-east-1", "audit").hasInsightSelectors());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void insightsAndAggregationPutOutsideTheStackStayWhereTheTemplateDoesNotChangeThem(boolean declared)
            throws Exception {
        CloudTrailService real = realTrails();
        String template = declared ? WITH_INSIGHTS : WITHOUT_VALIDATION;
        StackResource r = deployTrail(real, template);
        List<InsightSelector> insights = List.of(new InsightSelector("ApiErrorRateInsight", null));
        List<AggregationConfiguration> aggregation =
                List.of(new AggregationConfiguration("Data", List.of("RESOURCE_ACCESS")));
        real.putInsightSelectors("us-east-1", "audit", insights);
        real.putAggregationConfigurations("us-east-1", "audit", aggregation);

        updateTrail(real, r, template, template.replace("dest-bucket", "other-bucket"));

        assertEquals("other-bucket", real.getTrail("us-east-1", "audit").s3BucketName());
        assertEquals(insights, real.getInsightSelectors("us-east-1", "audit"));
        assertEquals(aggregation, real.getAggregationConfigurations("us-east-1", "audit"));
    }

    // --- Tags, KMSKeyId and the CloudWatch Logs delivery ---

    private static final String LOG_GROUP = "arn:aws:logs:us-east-1:111122223333:log-group:trail-logs:*";
    private static final String LOGS_ROLE = "arn:aws:iam::111122223333:role/trail-to-logs";
    private static final String WITH_SETTINGS = """
            {"TrailName":"audit","S3BucketName":"dest-bucket","KMSKeyId":"alias/trail-key",
             "CloudWatchLogsLogGroupArn":"%s","CloudWatchLogsRoleArn":"%s",
             "Tags":[{"Key":"team","Value":"a"},{"Key":"env","Value":"dev"}]}
            """.formatted(LOG_GROUP, LOGS_ROLE);
    private static final String BASE = """
            {"TrailName":"audit","S3BucketName":"dest-bucket"}
            """;

    @Test
    void createPassesTheTagsTheKeyAndTheLogDeliveryToTheService() throws Exception {
        Trail created = trail("audit", "arn:aws:cloudtrail:us-east-1:111122223333:trail/audit");
        when(trailService.createTrail(eq("us-east-1"), eq("audit"), eq("dest-bucket"), isNull(), isNull(),
                eq(true), eq(false), eq(false), eq(false), any(), any(), any(), any())).thenReturn(created);

        provisioner.provision(resource(), mapper.readTree(WITH_SETTINGS), context());

        verify(trailService).createTrail("us-east-1", "audit", "dest-bucket", null, null, true, false, false, false,
                Map.of("team", "a", "env", "dev"), "alias/trail-key", LOG_GROUP, LOGS_ROLE);
    }

    @Test
    void createStoresTheTagsTheKeyAndTheLogDelivery() throws Exception {
        CloudTrailService real = realTrails();

        StackResource r = deployTrail(real, WITH_SETTINGS);

        Trail stored = real.getTrail("us-east-1", "audit");
        assertEquals("alias/trail-key", stored.kmsKeyId());
        assertEquals(LOG_GROUP, stored.cloudWatchLogsLogGroupArn());
        assertEquals(LOGS_ROLE, stored.cloudWatchLogsRoleArn());
        assertEquals(Map.of("team", "a", "env", "dev"), real.listTags(r.getPhysicalId()));
    }

    @Test
    void changedSettingsApplyOnUpdate() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_SETTINGS);
        String changed = WITH_SETTINGS.replace("alias/trail-key", "alias/other-key")
                .replace("trail-logs", "other-logs").replace("trail-to-logs", "other-role")
                .replace("{\"Key\":\"env\",\"Value\":\"dev\"}", "{\"Key\":\"env\",\"Value\":\"prod\"}");

        updateTrail(real, r, WITH_SETTINGS, changed);

        Trail stored = real.getTrail("us-east-1", "audit");
        assertEquals("alias/other-key", stored.kmsKeyId());
        assertEquals(LOG_GROUP.replace("trail-logs", "other-logs"), stored.cloudWatchLogsLogGroupArn());
        assertEquals(LOGS_ROLE.replace("trail-to-logs", "other-role"), stored.cloudWatchLogsRoleArn());
        assertEquals(Map.of("team", "a", "env", "prod"), real.listTags(r.getPhysicalId()));
    }

    @Test
    void settingsDroppedFromTheTemplateAreClearedOnUpdate() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_SETTINGS);

        updateTrail(real, r, WITH_SETTINGS, BASE);

        Trail stored = real.getTrail("us-east-1", "audit");
        assertNull(stored.kmsKeyId());
        assertNull(stored.cloudWatchLogsLogGroupArn());
        assertNull(stored.cloudWatchLogsRoleArn());
        assertTrue(real.listTags(r.getPhysicalId()).isEmpty());
    }

    @Test
    void aTagTheTemplateDropsIsRemovedAndTheOthersStay() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, WITH_SETTINGS);
        String fewer = WITH_SETTINGS.replace(",{\"Key\":\"env\",\"Value\":\"dev\"}", "");

        updateTrail(real, r, WITH_SETTINGS, fewer);

        assertEquals(Map.of("team", "a"), real.listTags(r.getPhysicalId()));
    }

    @Test
    void settingsMadeOutsideTheStackSurviveAnUpdateThatNeverDeclaredThem() throws Exception {
        CloudTrailService real = realTrails();
        StackResource r = deployTrail(real, BASE);
        real.updateTrail("us-east-1", "audit", null, null, null, null, null, null, null,
                "alias/outside-key", LOG_GROUP, LOGS_ROLE);
        real.addTags(r.getPhysicalId(), Map.of("outside", "yes"));

        updateTrail(real, r, BASE, BASE.replace("dest-bucket", "other-bucket"));

        Trail stored = real.getTrail("us-east-1", "audit");
        assertEquals("alias/outside-key", stored.kmsKeyId());
        assertEquals(LOG_GROUP, stored.cloudWatchLogsLogGroupArn());
        assertEquals(LOGS_ROLE, stored.cloudWatchLogsRoleArn());
        assertEquals(Map.of("outside", "yes"), real.listTags(r.getPhysicalId()));
    }

    @Test
    void aLogGroupWithoutARoleIsRefused() throws Exception {
        CloudTrailService real = realTrails();

        AwsException e = assertThrows(AwsException.class, () -> deployTrail(real, """
                {"TrailName":"audit","S3BucketName":"dest-bucket","CloudWatchLogsLogGroupArn":"%s"}
                """.formatted(LOG_GROUP)));

        assertEquals("InvalidCloudWatchLogsRoleArnException", e.getErrorCode());
    }
}
