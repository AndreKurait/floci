package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.FilterRule;
import io.floci.aws.services.s3.model.LambdaNotification;
import io.floci.aws.services.s3.model.NotificationConfiguration;
import io.floci.aws.services.s3.model.QueueNotification;
import io.floci.aws.services.s3.model.RedirectAllRequestsTo;
import io.floci.aws.services.s3.model.TopicNotification;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::S3::Bucket} and {@code AWS::S3::BucketPolicy}. */
class S3CfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String NO_DUAL_STACK_REGION = "eu-isoe-west-1";

    private S3Service s3;
    private S3CfnProvisioner provisioner;
    private ProvisionContext ctx;

    @BeforeEach
    void setUp() {
        s3 = mock(S3Service.class);
        provisioner = new S3CfnProvisioner(s3);
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        when(engine.resolveJsonAttribute(any())).thenCallRealMethod();
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(i -> i.getArgument(0));
        // A bucket carrying a configuration no test declares, so every declared one is a change.
        when(s3.getBucketNotificationConfiguration(anyString())).thenReturn(queueNotification("existing"));
        when(s3.snapshotBucketConfiguration(anyString())).thenReturn("snapshot");
        ctx = new ProvisionContext(engine, REGION, "000000000000", "my-stack");
    }

    private static JsonNode props(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static StackResource resource(String logicalId, String type) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        return r;
    }

    private StackResource provisionBucket(String json) {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        provisioner.provision(r, props(json), ctx);
        return r;
    }

    @Test
    void loggingDefaultsToTheSourceBucketAndEscapesThePrefix() {
        provisionBucket("""
                {"BucketName":"source","LoggingConfiguration":{"LogFilePrefix":"logs/&<",
                  "TargetObjectKeyFormat":{"PartitionedPrefix":{}}}}
                """);
        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);
        verify(s3).putBucketLogging(eq("source"), xml.capture());
        assertEquals("source", XmlParser.extractFirst(xml.getValue(), "TargetBucket", null));
        assertEquals("logs/&<", XmlParser.extractFirst(xml.getValue(), "TargetPrefix", null));
        assertEquals("EventTime", XmlParser.extractFirst(xml.getValue(), "PartitionDateSource", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"7", "true"})
    void loggingPrefixUsesTheResolvedScalarText(String scalar) {
        provisionBucket("{\"BucketName\":\"source\",\"LoggingConfiguration\":{\"LogFilePrefix\":" + scalar + "}}");
        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);
        verify(s3).putBucketLogging(eq("source"), xml.capture());
        assertEquals(scalar, XmlParser.extractFirst(xml.getValue(), "TargetPrefix", null));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {}                                                    | 0
            {"SimplePrefix":{},"PartitionedPrefix":{}}             | 2
            {"PartitionedPrefix":{"PartitionDateSource":"Other"}} | 0
            """)
    void loggingKeyFormatMustMatchExactlyOneSchema(String format, int matches) {
        String template = "{\"LoggingConfiguration\":{\"TargetObjectKeyFormat\":" + format + "}}";
        AwsException failure = assertThrows(AwsException.class, () -> provisionBucket(template));
        assertEquals("InvalidRequest", failure.getErrorCode());
        assertEquals("Model validation failed (#/LoggingConfiguration/TargetObjectKeyFormat: #: "
                + matches + " subschemas matched instead of one)", failure.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketLogging(anyString(), anyString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"TargetObjectKeyFormat":{"SimplePrefix":{"unexpected":true}}} | extraneous key
            {"LogFilePrefix":{}} | expected type: String
            {"DestinationBucketName":[]} | expected type: String
            """)
    void malformedLoggingDoesNotCreateOrChangeABucket(String logging, String reason) {
        AwsException failure = assertThrows(AwsException.class, () -> provisionBucket(
                "{\"BucketName\":\"source\",\"LoggingConfiguration\":" + logging + "}"));
        assertTrue(failure.getMessage().contains(reason), failure.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketLogging(anyString(), anyString());
    }

    @Test
    void websiteConfigurationReachesTheBucketWithEveryMember() {
        provisionBucket("""
                {"BucketName":"source","WebsiteConfiguration":{"IndexDocument":"index.html","ErrorDocument":"a&b.html",
                  "RoutingRules":[
                    {"RoutingRuleCondition":{"KeyPrefixEquals":"docs/"},"RedirectRule":{"ReplaceKeyPrefixWith":""}},
                    {"RoutingRuleCondition":{"HttpErrorCodeReturnedEquals":404},"RedirectRule":{"Protocol":"https",
                      "HostName":"example.com","ReplaceKeyWith":"missing.html","HttpRedirectCode":302}}]}}
                """);

        WebsiteConfiguration website = websitePutOn("source");
        assertEquals("index.html", website.getIndexDocument());
        assertEquals("a&b.html", website.getErrorDocument());
        assertEquals(List.of(
                new WebsiteRoutingRule(new WebsiteRoutingRule.Condition("docs/", null),
                        new WebsiteRoutingRule.Redirect(null, null, "", null, null)),
                new WebsiteRoutingRule(new WebsiteRoutingRule.Condition(null, "404"),
                        new WebsiteRoutingRule.Redirect("https", "example.com", null, "missing.html", "302"))),
                website.getRoutingRules());
    }

    @Test
    void redirectAllRequestsReachesTheBucket() {
        provisionBucket("""
                {"BucketName":"source","WebsiteConfiguration":{"RedirectAllRequestsTo":{"HostName":"example.com",
                  "Protocol":"https"}}}
                """);

        RedirectAllRequestsTo redirect = websitePutOn("source").getRedirectAllRequestsTo();
        assertEquals("example.com", redirect.getHostName());
        assertEquals("https", redirect.getProtocol());
    }

    private WebsiteConfiguration websitePutOn(String bucket) {
        ArgumentCaptor<WebsiteConfiguration> website = ArgumentCaptor.forClass(WebsiteConfiguration.class);
        verify(s3).putBucketWebsite(eq(bucket), website.capture());
        return website.getValue();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {}                                                                       | A value for IndexDocument Suffix must be provided if RedirectAllRequestsTo is empty
            {"IndexDocument":"a/index.html"}                                         | The IndexDocument Suffix is not well formed
            {"IndexDocument":["index.html"]}                                         | Model validation failed (#/WebsiteConfiguration/IndexDocument: expected type: String, found: JSONArray)
            {"IndexDocument":"i","Suffix":"x"}                                       | Model validation failed (#/WebsiteConfiguration: extraneous key [Suffix] is not permitted)
            {"RedirectAllRequestsTo":{"Protocol":"https"}}                           | Model validation failed (#/WebsiteConfiguration/RedirectAllRequestsTo: required key [HostName] not found)
            {"IndexDocument":"i","RoutingRules":{}}                                  | Model validation failed (#/WebsiteConfiguration/RoutingRules: expected type: JSONArray, found: JSONObject)
            {"IndexDocument":"i","RoutingRules":[{}]}                                | Model validation failed (#/WebsiteConfiguration/RoutingRules/0: required key [RedirectRule] not found)
            {"IndexDocument":"i","RoutingRules":[{"RedirectRule":{"Protocol":"ftp"}}]} | Model validation failed (#/WebsiteConfiguration/RoutingRules/0/RedirectRule/Protocol: ftp is not a valid enum value)
            {"IndexDocument":"i","RoutingRules":[{"RedirectRule":{"HttpRedirectCode":"200"}}]} | The provided HTTP redirect code (200) is not valid. Valid codes are 3XX except 300.
            """)
    void invalidWebsiteConfigurationFailsBeforeCreatingTheBucket(String website, String message) {
        AwsException error = assertThrows(AwsException.class,
                () -> provisionBucket("{\"BucketName\":\"my-bucket\",\"WebsiteConfiguration\":" + website + "}"));

        assertEquals(message, error.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"BucketOwnerEnforced", "BucketOwnerPreferred", "ObjectWriter"})
    void ownershipControlsUseTheSameBucketConfigurationAsTheS3Api(String ownership) {
        provisionBucket("""
                {"BucketName":"my-bucket","OwnershipControls":{"Rules":[
                  {"ObjectOwnership":"%s"}]}}
                """.formatted(ownership));

        verify(s3).putBucketOwnershipControls("my-bucket",
                "<OwnershipControls xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                        + "<Rule><ObjectOwnership>" + ownership + "</ObjectOwnership></Rule></OwnershipControls>");
    }

    @Test
    void websiteRoutingRulesAreSetWithTheirConditions() {
        provisionBucket("""
                {"BucketName":"site","WebsiteConfiguration":{"IndexDocument":"index.html",
                 "RoutingRules":[{
                  "RoutingRuleCondition":{"KeyPrefixEquals":"docs/","HttpErrorCodeReturnedEquals":"404"},
                  "RedirectRule":{"HostName":"example.com","Protocol":"https","ReplaceKeyPrefixWith":"",
                   "HttpRedirectCode":"302"}},
                  {"RedirectRule":{"ReplaceKeyWith":"moved.html"}}]}}
                """);

        ArgumentCaptor<WebsiteConfiguration> website = ArgumentCaptor.forClass(WebsiteConfiguration.class);
        verify(s3).putBucketWebsite(eq("site"), website.capture());
        assertEquals(List.of(
                new WebsiteRoutingRule(new WebsiteRoutingRule.Condition("docs/", "404"),
                        new WebsiteRoutingRule.Redirect("https", "example.com", "", null, "302")),
                new WebsiteRoutingRule(null,
                        new WebsiteRoutingRule.Redirect(null, null, null, "moved.html", null))),
                website.getValue().getRoutingRules());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"RoutingRuleCondition":{"KeyPrefixEquals":"a"}} | InvalidRequest | Model validation failed \
            (#/WebsiteConfiguration/RoutingRules/0: required key [RedirectRule] not found)
            {"Condition":{"KeyPrefixEquals":"a"},"RedirectRule":{"HostName":"b"}} | InvalidRequest | Model \
            validation failed (#/WebsiteConfiguration/RoutingRules/0: extraneous key [Condition] is not permitted)
            {"RedirectRule":{"HttpRedirectCode":"30x"}} | MalformedXML | The XML you provided was not well-formed or \
            did not validate against our published schema
            """)
    void aRoutingRuleTheSchemaDoesNotAllowIsRefused(String rule, String code, String message) {
        assertRefused(code, message, () -> provisionBucket("""
                {"BucketName":"site","WebsiteConfiguration":{"IndexDocument":"index.html","RoutingRules":[%s]}}
                """.formatted(rule)));

        verify(s3, never()).putBucketWebsite(anyString(), any());
    }

    /** An earlier version took them for a stack and redirected nothing by them, so the website is as it was served. */
    @Test
    void aStackThatGoesBackToRoutingRulesS3DoesNotTakeGetsItsWebsiteWithoutThem() {
        for (String rule : List.of("{\"Condition\":{},\"RedirectRule\":{\"HostName\":\"b\"}}",
                "{\"RedirectRule\":{\"HttpRedirectCode\":\"200\"}}")) {
            JsonNode former = props("""
                    {"BucketName":"b","WebsiteConfiguration":{"IndexDocument":"index.html","ErrorDocument":"e.html",
                     "RoutingRules":[%s]}}
                    """.formatted(rule));
            StackResource r = resource("Bucket", "AWS::S3::Bucket");
            r.setPhysicalId("b");
            clearInvocations(s3);

            AwsException refused = assertThrows(AwsException.class,
                    () -> provisioner.provision(r, former, websiteUpdate(former, false)));
            assertEquals("InvalidRequest", refused.getErrorCode());
            provisioner.provision(r, former, websiteUpdate(former, true));

            verify(s3).putBucketWebsite(eq("b"), argThat(website -> website.getRoutingRules() == null
                    && "index.html".equals(website.getIndexDocument()) && "e.html".equals(website.getErrorDocument())));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", textBlock = """
            {"IndexDocument":"a/index.html","ErrorDocument":"e.html"} | a/index.html | e.html | none
            {"IndexDocument":"i.html","Suffix":"x"} | i.html | none | none
            {"RedirectAllRequestsTo":{"HostName":"example.com","Protocol":"ftp"}} | none | none | example.com
            """)
    void aStackThatGoesBackToAWebsiteS3DoesNotTakeGetsItsDocumentsOrRedirect(String website, String index,
                                                                             String error, String redirectHost) {
        JsonNode former = props("{\"BucketName\":\"b\",\"WebsiteConfiguration\":" + website + "}");
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        assertThrows(AwsException.class, () -> provisioner.provision(r, former, websiteUpdate(former, false)));
        verify(s3, never()).putBucketWebsite(anyString(), any());
        provisioner.provision(r, former, websiteUpdate(former, true));

        WebsiteConfiguration put = websitePutOn("b");
        assertEquals(index, put.getIndexDocument());
        assertEquals(error, put.getErrorDocument());
        assertEquals(redirectHost,
                put.getRedirectAllRequestsTo() == null ? null : put.getRedirectAllRequestsTo().getHostName());
    }

    @Test
    void anUnchangedWebsiteS3DoesNotTakeDoesNotStopAnUpdateOfTheTags() {
        JsonNode prior = props("""
                {"BucketName":"b","WebsiteConfiguration":{"IndexDocument":"a/index.html"}}
                """);
        JsonNode tagged = props("""
                {"BucketName":"b","WebsiteConfiguration":{"IndexDocument":"a/index.html"},
                 "Tags":[{"Key":"team","Value":"red"}]}
                """);
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        provisioner.provision(r, tagged, bucketUpdate(prior, tagged, false));

        verify(s3, never()).putBucketWebsite(anyString(), any());
        verify(s3, never()).deleteBucketWebsite(anyString());
    }

    private ProvisionContext websiteUpdate(JsonNode properties, boolean goesBack) {
        return bucketUpdate(props("{\"BucketName\":\"b\"}"), properties, goesBack);
    }

    private ProvisionContext bucketUpdate(JsonNode prior, JsonNode properties, boolean goesBack) {
        return new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b", event -> { }, prior,
                new PropertyChanges(PropertyChanges.between("AWS::S3::Bucket", true, prior, properties).byName(),
                        false, goesBack));
    }

    @Test
    void redirectAllCannotBeCombinedWithRoutingRules() {
        AwsException failure = assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName":"site","WebsiteConfiguration":{"RedirectAllRequestsTo":{"HostName":"example.com"},
                 "RoutingRules":[{"RedirectRule":{"HostName":"other.example.com"}}]}}
                """));

        assertEquals("RedirectAllRequestsTo cannot be provided in conjunction with other Routing Rules.",
                failure.getMessage());
        verify(s3, never()).putBucketWebsite(anyString(), any());
    }

    @Test
    void acceleratedBucketIsPutAsAnAccelerateConfiguration() {
        provisionBucket("""
                {"BucketName":"site","AccelerateConfiguration":{"AccelerationStatus":"Enabled"}}
                """);

        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);
        verify(s3).putBucketAccelerateConfiguration(eq("site"), xml.capture());
        assertEquals("Enabled", XmlParser.extractFirst(xml.getValue(), "Status", null));
    }

    @Test
    void aDefaultStorageClassIsPutAsADefaultStorageClassConfiguration() {
        provisionBucket("""
                {"BucketName":"cold","DefaultStorageClass":"INTELLIGENT_TIERING"}
                """);

        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);
        verify(s3).putBucketDefaultStorageClass(eq("cold"), xml.capture());
        assertTrue(xml.getValue().startsWith("<DefaultStorageClassConfiguration"), xml.getValue());
        assertEquals("INTELLIGENT_TIERING", XmlParser.extractFirst(xml.getValue(), "DefaultStorageClass", null));
    }

    @Test
    void aBucketWithoutADefaultStorageClassLeavesItAlone() {
        provisionBucket("""
                {"BucketName":"plain"}
                """);

        verify(s3, never()).putBucketDefaultStorageClass(anyString(), any());
    }

    @Test
    void anUpdateChangesTheDefaultStorageClass() {
        updateBucket("""
                {"BucketName":"b","DefaultStorageClass":"STANDARD"}
                """, """
                {"BucketName":"b","DefaultStorageClass":"INTELLIGENT_TIERING"}
                """);

        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);
        verify(s3).putBucketDefaultStorageClass(eq("b"), xml.capture());
        assertEquals("INTELLIGENT_TIERING", XmlParser.extractFirst(xml.getValue(), "DefaultStorageClass", null));
    }

    @Test
    void anUpdateThatDropsTheDefaultStorageClassSetsStandard() {
        updateBucket("""
                {"BucketName":"b","DefaultStorageClass":"INTELLIGENT_TIERING"}
                """, """
                {"BucketName":"b"}
                """);

        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);
        verify(s3).putBucketDefaultStorageClass(eq("b"), xml.capture());
        assertEquals("STANDARD", XmlParser.extractFirst(xml.getValue(), "DefaultStorageClass", null));
    }

    @Test
    void anUpdateOfABucketThatNeverDeclaredADefaultStorageClassLeavesItAlone() {
        updateBucket("""
                {"BucketName":"b"}
                """, """
                {"BucketName":"b"}
                """);

        verify(s3, never()).putBucketDefaultStorageClass(anyString(), any());
    }

    @Test
    void removingWebsiteAndAccelerationReturnsThemToTheirDefaults() {
        updateBucket("""
                {"BucketName":"b","WebsiteConfiguration":{"IndexDocument":"index.html"},
                 "AccelerateConfiguration":{"AccelerationStatus":"Enabled"}}
                """, """
                {"BucketName":"b"}
                """);

        verify(s3).deleteBucketWebsite("b");
        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);
        verify(s3).putBucketAccelerateConfiguration(eq("b"), xml.capture());
        assertEquals("Suspended", XmlParser.extractFirst(xml.getValue(), "Status", null));
    }

    @Test
    void removingPreviouslyDeclaredOwnershipRestoresTheBucketOwnerEnforcedDefault() {
        updateBucket("""
                {"BucketName": "b",
                 "OwnershipControls": {"Rules": [{"ObjectOwnership": "ObjectWriter"}]}}
                """, """
                {"BucketName": "b"}
                """);

        verify(s3).putBucketOwnershipControls("b",
                "<OwnershipControls xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                        + "<Rule><ObjectOwnership>BucketOwnerEnforced</ObjectOwnership></Rule></OwnershipControls>");
        verify(s3, never()).deleteBucketOwnershipControls(anyString());
    }

    @Test
    void removingPreviouslyDeclaredBucketEncryptionResetsTheDefault() {
        updateBucket("""
                {"BucketName": "b",
                 "BucketEncryption": {"ServerSideEncryptionConfiguration": [
                   {"ServerSideEncryptionByDefault": {"SSEAlgorithm": "aws:kms"}}]}}
                """, """
                {"BucketName": "b"}
                """);

        verify(s3).deleteBucketEncryption("b");
        verify(s3, never()).putBucketEncryption(anyString(), anyString());
    }

    @Test
    void removingPreviouslyDeclaredLifecycleDeletesEveryRule() {
        updateBucket("""
                {"BucketName": "b",
                 "LifecycleConfiguration": {"Rules": [{"Id": "r", "Status": "Enabled", "ExpirationInDays": 7}]}}
                """, """
                {"BucketName": "b"}
                """);

        verify(s3).deleteBucketLifecycle("b");
        verify(s3, never()).putBucketLifecycle(anyString(), anyString(), any());
    }

    @Test
    void removingPreviouslyDeclaredVersioningSuspendsTheBucket() {
        updateBucket("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Enabled"}}
                """, """
                {"BucketName": "b"}
                """);

        verify(s3).putBucketVersioning("b", "Suspended");
    }

    @Test
    void versioningStaysOnWhileObjectLockIsEnabled() {
        when(s3.isObjectLockEnabled("b")).thenReturn(true);
        updateBucket("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Enabled"}}
                """, """
                {"BucketName": "b"}
                """);

        verify(s3, never()).putBucketVersioning(anyString(), anyString());
    }

    @Test
    void anAccessControlIsWrittenOnceOwnershipEnablesAcls() {
        provisionBucket("""
                {"BucketName":"my-bucket","AccessControl":"LogDeliveryWrite",
                 "OwnershipControls":{"Rules":[{"ObjectOwnership":"ObjectWriter"}]}}
                """);

        InOrder order = inOrder(s3);
        order.verify(s3).putBucketOwnershipControls(eq("my-bucket"), anyString());
        order.verify(s3).putBucketAcl("my-bucket", "", "log-delivery-write", null, null, null, null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PublicRead", "PublicReadWrite", "LogDeliveryWrite", "AuthenticatedRead", "AwsExecRead"})
    void anAccessControlForOthersNeedsOwnershipThatEnablesAcls(String accessControl) {
        AwsException error = assertThrows(AwsException.class, () -> provisionBucket(
                "{\"BucketName\":\"my-bucket\",\"AccessControl\":\"" + accessControl + "\"}"));

        assertEquals("AccessControlListNotSupported", error.getErrorCode());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketAcl(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Private", "BucketOwnerRead", "BucketOwnerFullControl"})
    void anAccessControlForTheOwnerNeedsNoOwnershipAndWritesNoAcl(String accessControl) {
        provisionBucket("{\"BucketName\":\"my-bucket\",\"AccessControl\":\"" + accessControl + "\"}");

        verify(s3).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketAcl(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anUpdateToACannedAclForObjectsTakesThePublicAclAway() {
        when(s3.bucketAclsEnabled("b")).thenReturn(true);
        updateBucket("""
                {"BucketName": "b", "AccessControl": "PublicRead",
                 "OwnershipControls": {"Rules": [{"ObjectOwnership": "ObjectWriter"}]}}
                """, """
                {"BucketName": "b", "AccessControl": "BucketOwnerFullControl"}
                """);

        InOrder order = inOrder(s3);
        order.verify(s3).putBucketAcl("b", "", "private", null, null, null, null, null);
        order.verify(s3).putBucketOwnershipControls(eq("b"), contains("BucketOwnerEnforced"));
    }

    @Test
    void anUnknownAccessControlFailsBeforeCreatingTheBucket() {
        AwsException error = assertThrows(AwsException.class,
                () -> provisionBucket("{\"BucketName\":\"my-bucket\",\"AccessControl\":\"Bogus\"}"));

        assertEquals("Invalid AccessControl value: Bogus", error.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
    }

    @Test
    void aPublicAclBlockedByBlockPublicAccessFailsAndRemovesTheNewBucket() {
        doThrow(new AwsException("AccessDenied", "Access Denied", 403)).when(s3)
                .putBucketAcl(any(), any(), any(), any(), any(), any(), any(), any());

        AwsException error = assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName":"my-bucket","AccessControl":"PublicRead",
                 "PublicAccessBlockConfiguration":{"BlockPublicAcls":true},
                 "OwnershipControls":{"Rules":[{"ObjectOwnership":"ObjectWriter"}]}}
                """));

        assertEquals("AccessDenied", error.getErrorCode());
        InOrder order = inOrder(s3);
        order.verify(s3).putPublicAccessBlock(eq("my-bucket"), anyString());
        order.verify(s3).putBucketAcl("my-bucket", "", "public-read", null, null, null, null, null);
        verify(s3).deleteBucket("my-bucket");
    }

    @Test
    void removingAccessControlPutsThePrivateAclBackWhileAclsStillApply() {
        when(s3.bucketAclsEnabled("b")).thenReturn(true);
        updateBucket("""
                {"BucketName": "b", "AccessControl": "LogDeliveryWrite",
                 "OwnershipControls": {"Rules": [{"ObjectOwnership": "ObjectWriter"}]}}
                """, """
                {"BucketName": "b"}
                """);

        InOrder order = inOrder(s3);
        order.verify(s3).putBucketAcl("b", "", "private", null, null, null, null, null);
        order.verify(s3).putBucketOwnershipControls(eq("b"), contains("BucketOwnerEnforced"));
    }

    @Test
    void aNewlyDeclaredPrivateAccessControlReplacesAnAclSetOutsideTheStack() {
        when(s3.bucketAclsEnabled("b")).thenReturn(true);
        updateBucket("{\"BucketName\": \"b\"}", "{\"BucketName\": \"b\", \"AccessControl\": \"Private\"}");

        verify(s3).putBucketAcl("b", "", "private", null, null, null, null, null);
    }

    @Test
    void aPrivateAccessControlIsWrittenWhenTheUpdateBringsTheStoredAclBackIntoEffect() {
        when(s3.bucketAclsEnabled("b")).thenReturn(false, true);
        updateBucket("{\"BucketName\": \"b\"}", """
                {"BucketName": "b", "AccessControl": "Private",
                 "OwnershipControls": {"Rules": [{"ObjectOwnership": "ObjectWriter"}]}}
                """);

        InOrder order = inOrder(s3);
        order.verify(s3).putBucketOwnershipControls(eq("b"), contains("ObjectWriter"));
        order.verify(s3).putBucketAcl("b", "", "private", null, null, null, null, null);
    }

    @Test
    void removingAccessControlFromABucketWithEnforcedOwnershipWritesNoAcl() {
        updateBucket("""
                {"BucketName": "b", "AccessControl": "Private"}
                """, """
                {"BucketName": "b"}
                """);

        verify(s3, never()).putBucketAcl(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void omittedOwnershipDoesNotChangeANewOrUnmanagedBucket() {
        provisionBucket("{\"BucketName\":\"my-bucket\"}");
        updateBucket("{\"BucketName\": \"b\"}", "{\"BucketName\": \"b\"}");

        verify(s3, never()).deleteBucketOwnershipControls(anyString());
        verify(s3, never()).putBucketOwnershipControls(anyString(), anyString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"Rules":[{"ObjectOwnership":"Bogus"}]}                    | The XML you provided was not well-formed or did not validate against our published schema.
            {"Rules":[{}]}                                               | Model validation failed (#/OwnershipControls/Rules/0: required key [ObjectOwnership] not found)
            {"Rules":[{"ObjectOwnership":["BucketOwnerEnforced"]}]}    | Model validation failed (#/OwnershipControls/Rules/0/ObjectOwnership: expected type: String, found: JSONArray)
            {"Rules":[]}                                                 | The XML you provided was not well-formed or did not validate against our published schema.
            {"Rules":"not-an-array"}                                     | Model validation failed (#/OwnershipControls/Rules: expected type: JSONArray, found: String)
            """)
    void invalidOwnershipControlsFailBeforeCreatingTheBucket(String controls, String message) {
        AwsException error = assertThrows(AwsException.class,
                () -> provisionBucket("{\"BucketName\":\"my-bucket\",\"OwnershipControls\":" + controls + "}"));

        assertEquals(message, error.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketOwnershipControls(anyString(), anyString());
    }

    @Test
    void multipleOwnershipRulesFailBeforeCreatingTheBucket() {
        AwsException error = assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName":"my-bucket","OwnershipControls":{"Rules":[
                  {"ObjectOwnership":"ObjectWriter"},
                  {"ObjectOwnership":"BucketOwnerEnforced"}]}}
                """));

        assertEquals("The XML you provided was not well-formed or did not validate against our published schema.",
                error.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketOwnershipControls(anyString(), anyString());
    }

    /**
     * The registry schema allows only {@code Rules} on the controls and only {@code ObjectOwnership}
     * on a rule, no rule listed twice, and an object, a list or a string at each level. An unknown
     * key is reported ahead of a wrong type beside it, and the schema is checked before S3's own
     * rules, so a repeated rule is refused for the repetition rather than for the rule count.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"Rules": [{"ObjectOwnership": "ObjectWriter"}], "Rule": []}                          | #/OwnershipControls: extraneous key [Rule] is not permitted
            {"Rule": [{"ObjectOwnership": "ObjectWriter"}]}                                       | #/OwnershipControls: extraneous key [Rule] is not permitted
            {"Rules": "ObjectWriter", "Extra": 1}                                                 | #/OwnershipControls: extraneous key [Extra] is not permitted
            {"Rules": [{"ObjectOwnership": "ObjectWriter"}], "ObjectOwnership": "ObjectWriter"}   | #/OwnershipControls: extraneous key [ObjectOwnership] is not permitted
            {"Rules": [{"ObjectOwnership": "ObjectWriter", "Owner": "me"}]}                       | #/OwnershipControls/Rules/0: extraneous key [Owner] is not permitted
            {"Rules": [{"Objectownership": "ObjectWriter"}]}                                      | #/OwnershipControls/Rules/0: extraneous key [Objectownership] is not permitted
            {"Rules": [{"Rules": []}]}                                                            | #/OwnershipControls/Rules/0: extraneous key [Rules] is not permitted
            {"Rules": [{"ObjectOwnership": "ObjectWriter"}, {"ObjectOwnership": "ObjectWriter"}]} | #/OwnershipControls/Rules: array items are not unique
            {"Rules": [{"ObjectOwnership": "ObjectWriter"}, {"ObjectOwnership": "BucketOwnerPreferred"}, {"ObjectOwnership": "ObjectWriter"}]} | #/OwnershipControls/Rules: array items are not unique
            "BucketOwnerEnforced"                                                                 | #/OwnershipControls: expected type: JSONObject, found: String
            [{"Rules": [{"ObjectOwnership": "ObjectWriter"}]}]                                    | #/OwnershipControls: expected type: JSONObject, found: JSONArray
            {"Rules": {"ObjectOwnership": "ObjectWriter"}}                                        | #/OwnershipControls/Rules: expected type: JSONArray, found: JSONObject
            {"Rules": ["ObjectWriter"]}                                                           | #/OwnershipControls/Rules/0: expected type: JSONObject, found: String
            {"Rules": [{"ObjectOwnership": {"Mode": "ObjectWriter"}}]}                            | #/OwnershipControls/Rules/0/ObjectOwnership: expected type: String, found: JSONObject
            """)
    void ownershipControlsTheSchemaRefusesFailBeforeCreatingTheBucket(String controls, String reason) {
        assertOwnershipControlsFailModelValidation(controls, reason);
    }

    /**
     * Every rule is checked on its own before any repeat, so a malformed rule fails for its own
     * fault, as a single one does, whether it is the repeated rule or comes after a repeat.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"Rules": [{}, {}]}                                                                       | #/OwnershipControls/Rules/0: required key [ObjectOwnership] not found
            {"Rules": ["ObjectWriter", "ObjectWriter"]}                                               | #/OwnershipControls/Rules/0: expected type: JSONObject, found: String
            {"Rules": [{"ObjectOwnership": "ObjectWriter"}, {"ObjectOwnership": "ObjectWriter"}, {}]} | #/OwnershipControls/Rules/2: required key [ObjectOwnership] not found
            """)
    void aRepeatedRuleIsCheckedOnItsOwnFirst(String controls, String reason) {
        assertOwnershipControlsFailModelValidation(controls, reason);
    }

    private void assertOwnershipControlsFailModelValidation(String controls, String reason) {
        AwsException e = assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "my-bucket", "OwnershipControls": %s}
                """.formatted(controls)));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (" + reason + ")", e.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketOwnershipControls(anyString(), anyString());
    }

    @Test
    void anOwnershipRuleTheSchemaRefusesFailsAnUpdateBeforeTheBucketChanges() {
        AwsException e = assertThrows(AwsException.class, () -> updateBucket("""
                {"BucketName": "b", "OwnershipControls": {"Rules": [{"ObjectOwnership": "ObjectWriter"}]}}
                """, """
                {"BucketName": "b", "Tags": [{"Key": "k", "Value": "v"}],
                 "OwnershipControls": {"Rules": [{"ObjectOwnership": "BucketOwnerEnforced", "Owner": "me"}]}}
                """));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/OwnershipControls/Rules/0: extraneous key [Owner] is not permitted)",
                e.getMessage());
        verify(s3, never()).deleteBucketCors(anyString());
        verify(s3, never()).putBucketTagging(anyString(), any());
        verify(s3, never()).putBucketOwnershipControls(anyString(), anyString());
        verify(s3, never()).deleteBucketOwnershipControls(anyString());
    }

    @Test
    void refIsTheBucketNameAndGetAttExposesTheDocumentedAttributes() {
        StackResource r = provisionBucket("""
                {"BucketName": "my-bucket"}
                """);

        verify(s3).createBucket("my-bucket", REGION);
        assertEquals("my-bucket", r.getPhysicalId(), "Ref is the bucket name");
        // Every readOnlyProperty in aws-s3-bucket.json, plus BucketName which the template engine
        // resolves for Fn::GetAtt.
        assertEquals(Map.of(
                "Arn", "arn:aws:s3:::my-bucket",
                "DomainName", "my-bucket.s3.amazonaws.com",
                "RegionalDomainName", "my-bucket.s3.us-east-1.amazonaws.com",
                "DualStackDomainName", "my-bucket.s3.dualstack.us-east-1.amazonaws.com",
                // us-east-1 is one of the nine regions that keep the legacy dash form, and AWS's
                // WebsiteURL ends with a slash (the AWS::S3::Bucket schema example).
                "WebsiteURL", "http://my-bucket.s3-website-us-east-1.amazonaws.com/",
                "BucketName", "my-bucket"), r.getAttributes());
    }

    /**
     * The defect Greptile flagged on the migration PR, pre-existing rather than introduced there:
     * an unnamed bucket was renamed on every update, creating a second bucket and orphaning the
     * first with its objects. BucketName is createOnly in aws-s3-bucket.json, so an unchanged
     * template must keep its physical id.
     */
    @Test
    void anUnnamedBucketKeepsItsNameAcrossUpdates() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("my-stack-bucket-abc123def456");
        provisioner.provision(r, props("{}"),
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack",
                        "my-stack-bucket-abc123def456"));

        assertEquals("my-stack-bucket-abc123def456", r.getPhysicalId());
        // The bucket already exists under this name. Outside us-east-1 CreateBucket would answer
        // BucketAlreadyOwnedByYou, so the update must not create; it still reconciles configuration.
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3).deleteBucketCors("my-stack-bucket-abc123def456");
    }

    @Test
    void anUpdateThatRenamesTheBucketStillCreatesIt() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("my-stack-bucket-abc123def456");
        provisioner.provision(r, props("{\"BucketName\": \"renamed\"}"),
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack",
                        "my-stack-bucket-abc123def456"));

        // A replacing update: the derived name differs from the prior id, so the new bucket must
        // be created. This is why the guard asks reusesPriorEntity and not isUpdate.
        assertEquals("renamed", r.getPhysicalId());
        verify(s3).createBucket("renamed", REGION);
    }

    /**
     * A rename is a replacing update: the prior bucket is reported for the post-commit cleanup and
     * deleted once the update commits, exactly as AWS replaces a bucket whose BucketName changed.
     */
    @Test
    void renamingTheBucketReplacesItAndReportsTheOldNameForCleanup() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("old-bucket");
        provisioner.provision(r, props("{\"BucketName\": \"new-bucket\"}"), replacingContext("old-bucket"));

        assertEquals("new-bucket", r.getPhysicalId());
        verify(s3).createBucket("new-bucket", REGION);
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old-bucket", provisioner.updateCleanupPhysicalId(r));

        UpdateCleanupResult result = provisioner.completeUpdate(r);
        verify(s3).deleteBucket("old-bucket");
        assertEquals(new UpdateCleanupResult(true, true, "old-bucket", 0, null), result);

        provisioner.clearUpdate(r);
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertNull(provisioner.updateCleanupPhysicalId(r));
    }

    /** A rename whose delete is finally done leaves nothing owed. */
    @Test
    void aCommittedReplacementWhoseOldBucketIsAlreadyGoneCompletesCleanup() {
        doThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404))
                .when(s3).deleteBucket("old-bucket");
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("old-bucket");
        provisioner.provision(r, props("{\"BucketName\": \"new-bucket\"}"), replacingContext("old-bucket"));

        assertDoesNotThrow(() -> provisioner.completeUpdate(r));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    /**
     * A later resource failing the update rolls the rename back: the resource names the old bucket
     * again, with the attributes it had, and the replacement the attempt created is deleted.
     */
    @Test
    void rollingBackAReplacingUpdateRestoresTheOldBucketAndDeletesTheReplacement() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("old-bucket");
        r.getAttributes().put("BucketName", "old-bucket");
        r.getAttributes().put("Arn", "arn:aws:s3:::old-bucket");
        provisioner.provision(r, props("{\"BucketName\": \"new-bucket\"}"), replacingContext("old-bucket"));

        assertEquals("new-bucket", r.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals("old-bucket", r.getPhysicalId());
        assertEquals("arn:aws:s3:::old-bucket", r.getAttributes().get("Arn"));
        verify(s3).deleteBucket("new-bucket");
    }

    /** A bucket already gone when its replacement is undone is not a rollback failure. */
    @Test
    void aReplacementAlreadyGoneWhenRolledBackDoesNotFailTheRollback() {
        doThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404))
                .when(s3).deleteBucket("new-bucket");
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("old-bucket");
        provisioner.provision(r, props("{\"BucketName\": \"new-bucket\"}"), replacingContext("old-bucket"));

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("old-bucket", r.getPhysicalId());
    }

    // Catches: a create or a rename that goes on with the bucket us-east-1's CreateBucket answers for.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBucketTheAccountHasAlreadyIsNotTakenOver(boolean renamed) {
        when(s3.ownsBucket("new-bucket")).thenReturn(true);
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId(renamed ? "old-bucket" : null);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "new-bucket", "Tags": [{"Key": "k", "Value": "v"}]}
                """), renamed ? replacingContext("old-bucket") : ctx));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("new-bucket already exists", refused.getMessage());
        assertEquals(renamed ? "old-bucket" : null, r.getPhysicalId());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketTagging(anyString(), any());
        verify(s3, never()).restoreBucketConfiguration(anyString(), any());
        verify(s3, never()).deleteBucket(anyString());
    }

    private ProvisionContext replacingContext(String priorPhysicalId) {
        return new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    /** ISO-E publishes no S3 dual-stack endpoint, so the attribute is absent rather than invented. */
    @Test
    void aBucketInARegionWithoutS3DualStackHasNoDualStackDomainName() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        provisioner.provision(r, props("{\"BucketName\": \"my-bucket\"}"),
                new ProvisionContext(ctx.engine(), NO_DUAL_STACK_REGION, "000000000000", "my-stack"));

        assertEquals("my-bucket.s3.eu-isoe-west-1.cloud.adc-e.uk", r.getAttributes().get("RegionalDomainName"));
        assertFalse(r.getAttributes().containsKey("DualStackDomainName"));
        assertEquals("arn:aws-iso-e:s3:::my-bucket", r.getAttributes().get("Arn"));
    }

    /**
     * An update arrives with the prior attributes already on the resource, so a dual-stack host
     * recorded before the region's availability was known has to be removed, not just not written.
     */
    @Test
    void anUpdateInARegionWithoutS3DualStackDropsAStaleDualStackDomainName() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("my-bucket");
        r.getAttributes().put("DualStackDomainName", "my-bucket.s3.dualstack.eu-isoe-west-1.cloud.adc-e.uk");
        provisioner.provision(r, props("{\"BucketName\": \"my-bucket\"}"),
                new ProvisionContext(ctx.engine(), NO_DUAL_STACK_REGION, "000000000000", "my-stack", "my-bucket"));

        assertFalse(r.getAttributes().containsKey("DualStackDomainName"), "attributes: " + r.getAttributes());
    }

    @Test
    void anUnnamedBucketGetsALowerCasedStackScopedName() {
        StackResource r = provisionBucket("{}");

        String name = r.getPhysicalId();
        assertTrue(name.startsWith("my-stack-bucket-"), name);
        assertEquals(name.toLowerCase(), name, "S3 bucket names must be lower case");
        assertTrue(name.length() <= 63, "bucket names cap at 63 characters: " + name);
    }

    /**
     * A bucket with no CORS block has its configuration cleared rather than left alone, so an
     * update that removes CorsConfiguration actually removes it from the bucket.
     */
    @Test
    void absentCorsConfigurationClearsAnyExistingRules() {
        provisionBucket("""
                {"BucketName": "b"}
                """);

        verify(s3).deleteBucketCors("b");
        verify(s3, never()).putBucketCors(anyString(), anyString());
    }

    @Test
    void corsRulesBecomeS3CorsConfigurationXml() {
        ArgumentCaptor<String> xml = ArgumentCaptor.forClass(String.class);

        provisionBucket("""
                {
                  "BucketName": "b",
                  "CorsConfiguration": {
                    "CorsRules": [
                      {
                        "Id": "rule-1",
                        "AllowedHeaders": ["*"],
                        "AllowedMethods": ["GET", "PUT"],
                        "AllowedOrigins": ["https://example.com"],
                        "ExposedHeaders": ["ETag"],
                        "MaxAge": "3600"
                      }
                    ]
                  }
                }
                """);

        verify(s3).putBucketCors(anyString(), xml.capture());
        String body = xml.getValue();
        assertTrue(body.contains("<ID>rule-1</ID>"), body);
        assertTrue(body.contains("<AllowedMethod>GET</AllowedMethod>"), body);
        assertTrue(body.contains("<AllowedMethod>PUT</AllowedMethod>"), body);
        assertTrue(body.contains("<AllowedOrigin>https://example.com</AllowedOrigin>"), body);
        // The CFN property is ExposedHeaders but the S3 XML element is ExposeHeader.
        assertTrue(body.contains("<ExposeHeader>ETag</ExposeHeader>"), body);
        assertTrue(body.contains("<MaxAgeSeconds>3600</MaxAgeSeconds>"), body);
    }

    @Test
    void anEmptyCorsRuleListIsTreatedAsNoCors() {
        provisionBucket("""
                {"BucketName": "b", "CorsConfiguration": {"CorsRules": []}}
                """);

        verify(s3).deleteBucketCors("b");
        verify(s3, never()).putBucketCors(anyString(), anyString());
    }

    @Test
    void versioningIsAppliedOnlyWhenAStatusIsGiven() {
        provisionBucket("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Enabled"}}
                """);
        verify(s3).putBucketVersioning("b", "Enabled");

        provisionBucket("""
                {"BucketName": "c"}
                """);
        verify(s3, never()).putBucketVersioning("c", null);
    }

    @Test
    void objectLockEnabledOnCreateAlsoEnablesVersioning() {
        provisionBucket("""
                {"BucketName": "b", "ObjectLockEnabled": true,
                 "ObjectLockConfiguration": {"ObjectLockEnabled": "Enabled",
                   "Rule": {"DefaultRetention": {"Mode": "GOVERNANCE", "Days": 1}}}}
                """);

        verify(s3).enableObjectLockOnCreate("b");
        verify(s3).putObjectLockConfiguration("b", "GOVERNANCE", "Days", 1);
    }

    @Test
    void aRetentionInYearsIsAppliedAsYears() {
        provisionBucket("""
                {"BucketName": "b", "ObjectLockEnabled": true,
                 "ObjectLockConfiguration": {"ObjectLockEnabled": "Enabled",
                   "Rule": {"DefaultRetention": {"Mode": "COMPLIANCE", "Years": 2}}}}
                """);

        verify(s3).putObjectLockConfiguration("b", "COMPLIANCE", "Years", 2);
    }

    @Test
    void objectLockEnabledWithoutAConfigurationEnablesNothingElse() {
        provisionBucket("""
                {"BucketName": "b", "ObjectLockEnabled": true}
                """);

        verify(s3).enableObjectLockOnCreate("b");
        verify(s3, never()).putObjectLockConfiguration(anyString(), any(), any(), anyInt());
    }

    @Test
    void anUpdateAddingTheLockGoesThroughPutObjectLockConfiguration() {
        updateBucket("""
                {"BucketName": "b"}
                """, """
                {"BucketName": "b", "ObjectLockEnabled": true}
                """);

        verify(s3, never()).enableObjectLockOnCreate(anyString());
        verify(s3).putObjectLockConfiguration("b", null, null, 0);
    }

    @Test
    void anUpdateLeavesTheRetentionAnEnabledLockCarries() {
        when(s3.isObjectLockEnabled("b")).thenReturn(true);
        updateBucket("""
                {"BucketName": "b"}
                """, """
                {"BucketName": "b", "ObjectLockEnabled": true,
                 "Tags": [{"Key": "k", "Value": "v"}]}
                """);

        verify(s3, never()).enableObjectLockOnCreate(anyString());
        verify(s3, never()).putObjectLockConfiguration(anyString(), any(), any(), anyInt());
    }

    @Test
    void aRetentionWithoutAModeFailsTheResource() {
        assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "b", "ObjectLockEnabled": true,
                 "ObjectLockConfiguration": {"ObjectLockEnabled": "Enabled",
                   "Rule": {"DefaultRetention": {"Days": 7}}}}
                """));

        verify(s3, never()).putObjectLockConfiguration(anyString(), any(), any(), anyInt());
    }

    @Test
    void aModeWithoutAPeriodFailsTheResource() {
        assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "b", "ObjectLockEnabled": true,
                 "ObjectLockConfiguration": {"ObjectLockEnabled": "Enabled",
                   "Rule": {"DefaultRetention": {"Mode": "GOVERNANCE"}}}}
                """));

        verify(s3, never()).putObjectLockConfiguration(anyString(), any(), any(), anyInt());
    }

    @Test
    void aRetentionWithBothPeriodsFailsTheResource() {
        assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "b", "ObjectLockEnabled": true,
                 "ObjectLockConfiguration": {"ObjectLockEnabled": "Enabled",
                   "Rule": {"DefaultRetention": {"Mode": "GOVERNANCE", "Days": 7, "Years": 1}}}}
                """));

        verify(s3, never()).putObjectLockConfiguration(anyString(), any(), any(), anyInt());
    }

    @Test
    void anUpdateChangesTheDefaultRetention() {
        updateBucket("""
                {"BucketName": "b"}
                """, """
                {"BucketName": "b", "ObjectLockEnabled": true,
                 "ObjectLockConfiguration": {"ObjectLockEnabled": "Enabled",
                   "Rule": {"DefaultRetention": {"Mode": "COMPLIANCE", "Years": 3}}}}
                """);

        verify(s3, never()).enableObjectLockOnCreate(anyString());
        verify(s3).putObjectLockConfiguration("b", "COMPLIANCE", "Years", 3);
    }

    @Test
    void aConfigurationWithoutAnEnabledLockIsNotApplied() {
        provisionBucket("""
                {"BucketName": "b",
                 "ObjectLockConfiguration": {"Rule": {"DefaultRetention": {"Mode": "GOVERNANCE", "Days": 1}}}}
                """);

        verify(s3, never()).enableObjectLockOnCreate(anyString());
        verify(s3, never()).putObjectLockConfiguration(anyString(), any(), any(), anyInt());
    }

    private NotificationConfiguration provisionedNotifications(String json) {
        ArgumentCaptor<NotificationConfiguration> config = ArgumentCaptor.forClass(NotificationConfiguration.class);
        provisionBucket(json);
        verify(s3).putBucketNotificationConfiguration(eq("b"), config.capture());
        return config.getValue();
    }

    /**
     * CloudFormation names one Event per entry and the API takes a list, so each entry is one API
     * configuration. Two entries for the same function stay two configurations.
     */
    @Test
    void notificationEntriesBecomeOneApiConfigurationEachWithTheirFilters() {
        NotificationConfiguration config = provisionedNotifications("""
                {
                  "BucketName": "b",
                  "NotificationConfiguration": {
                    "QueueConfigurations": [
                      {"Event": "s3:ObjectRemoved:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:q"}
                    ],
                    "TopicConfigurations": [
                      {"Event": "s3:ObjectRestore:Completed", "Topic": "arn:aws:sns:us-east-1:000000000000:t"}
                    ],
                    "LambdaConfigurations": [
                      {"Event": "s3:ObjectCreated:*", "Function": "arn:aws:lambda:us-east-1:000000000000:function:f",
                       "Filter": {"S3Key": {"Rules": [{"Name": "prefix", "Value": "images/"},
                                                      {"Name": "suffix", "Value": ".webp"}]}}},
                      {"Event": "s3:ObjectTagging:Put", "Function": "arn:aws:lambda:us-east-1:000000000000:function:f"}
                    ]
                  }
                }
                """);

        assertEquals(List.of(new QueueNotification("", "arn:aws:sqs:us-east-1:000000000000:q",
                List.of("s3:ObjectRemoved:*"), List.of())), config.getQueueConfigurations());
        assertEquals(List.of(new TopicNotification("", "arn:aws:sns:us-east-1:000000000000:t",
                List.of("s3:ObjectRestore:Completed"), List.of())), config.getTopicConfigurations());
        assertEquals(List.of(
                new LambdaNotification("", "arn:aws:lambda:us-east-1:000000000000:function:f",
                        List.of("s3:ObjectCreated:*"),
                        List.of(new FilterRule("prefix", "images/"), new FilterRule("suffix", ".webp"))),
                new LambdaNotification("", "arn:aws:lambda:us-east-1:000000000000:function:f",
                        List.of("s3:ObjectTagging:Put"), List.of())),
                config.getLambdaFunctionConfigurations());
        assertFalse(config.isEventBridgeEnabled());
    }

    @ParameterizedTest
    @CsvSource({"true,true", "false,false"})
    void eventBridgeConfigurationSetsDeliveryAsDeclared(String declared, boolean enabled) {
        NotificationConfiguration config = provisionedNotifications("""
                {"BucketName": "b",
                 "NotificationConfiguration": {"EventBridgeConfiguration": {"EventBridgeEnabled": %s}}}
                """.formatted(declared));

        assertEquals(enabled, config.isEventBridgeEnabled());
    }

    /**
     * Omitted and explicitly empty differ. An undeclared configuration is left alone, as the other
     * properties here are, so a configuration put on the bucket outside the stack survives an
     * update. A declared empty one is applied, which clears the bucket's.
     */
    @Test
    void anUndeclaredNotificationConfigurationLeavesTheBucketAlone() {
        provisionBucket("""
                {"BucketName": "b"}
                """);

        verify(s3, never()).putBucketNotificationConfiguration(anyString(), any());
    }

    private void updateBucket(String priorProperties, String properties) {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");
        provisioner.provision(r, props(properties), new ProvisionContext(ctx.engine(), REGION,
                "000000000000", "my-stack", "b", event -> { }, props(priorProperties)));
    }

    /** AWS clears the configuration when an update removes the property. */
    @Test
    void anUpdateThatRemovesTheNotificationConfigurationClearsIt() {
        ArgumentCaptor<NotificationConfiguration> config = ArgumentCaptor.forClass(NotificationConfiguration.class);

        updateBucket("""
                {"BucketName": "b", "NotificationConfiguration": {"QueueConfigurations": [
                  {"Event": "s3:ObjectCreated:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:q"}]}}
                """, """
                {"BucketName": "b"}
                """);

        verify(s3).putBucketNotificationConfiguration(eq("b"), config.capture());
        assertTrue(config.getValue().isEmpty());
    }

    /** An update of a bucket whose template never declared the property leaves its configuration alone. */
    @Test
    void anUpdateOfABucketThatNeverDeclaredTheNotificationConfigurationLeavesItAlone() {
        updateBucket("""
                {"BucketName": "b"}
                """, """
                {"BucketName": "b", "Tags": [{"Key": "k", "Value": "v"}]}
                """);

        verify(s3, never()).putBucketNotificationConfiguration(anyString(), any());
    }

    @Test
    void aDeclaredEmptyNotificationConfigurationClearsTheBucket() {
        NotificationConfiguration config = provisionedNotifications("""
                {"BucketName": "b", "NotificationConfiguration": {}}
                """);

        assertTrue(config.isEmpty());
    }

    /** The registry schema's required keys at each level, reported before S3 is called. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"QueueConfigurations": [{"Queue": "arn:aws:sqs:us-east-1:000000000000:q"}]}                  | #/NotificationConfiguration/QueueConfigurations/0: required key [Event] not found
            {"QueueConfigurations": [{"Event": "s3:ObjectCreated:*"}]}                                     | #/NotificationConfiguration/QueueConfigurations/0: required key [Queue] not found
            {"TopicConfigurations": [{"Event": "s3:ObjectCreated:*"}]}                                     | #/NotificationConfiguration/TopicConfigurations/0: required key [Topic] not found
            {"LambdaConfigurations": [{"Event": "s3:ObjectCreated:*"}]}                                    | #/NotificationConfiguration/LambdaConfigurations/0: required key [Function] not found
            {"LambdaConfigurations": [{"Event": "e", "Function": "f", "Filter": {}}]}                       | #/NotificationConfiguration/LambdaConfigurations/0/Filter: required key [S3Key] not found
            {"LambdaConfigurations": [{"Event": "e", "Function": "f", "Filter": {"S3Key": {}}}]}           | #/NotificationConfiguration/LambdaConfigurations/0/Filter/S3Key: required key [Rules] not found
            {"LambdaConfigurations": [{"Event": "e", "Function": "f", "Filter": {"S3Key": {"Rules": [{"Value": "v"}]}}}]} | #/NotificationConfiguration/LambdaConfigurations/0/Filter/S3Key/Rules/0: required key [Name] not found
            {"LambdaConfigurations": [{"Event": "e", "Function": "f", "Filter": {"S3Key": {"Rules": [{"Name": "prefix"}]}}}]} | #/NotificationConfiguration/LambdaConfigurations/0/Filter/S3Key/Rules/0: required key [Value] not found
            {"EventBridgeConfiguration": {}}                                                               | #/NotificationConfiguration/EventBridgeConfiguration: required key [EventBridgeEnabled] not found
            {"EventBridgeConfiguration": {"EventBridgeEnabled": "yes"}}                                    | #/NotificationConfiguration/EventBridgeConfiguration/EventBridgeEnabled: expected type: Boolean, found: String
            {"QueueConfigurations": {"Event": "e", "Queue": "q"}}                                           | #/NotificationConfiguration/QueueConfigurations: expected type: JSONArray, found: JSONObject
            {"TopicConfigurations": 5}                                                                     | #/NotificationConfiguration/TopicConfigurations: expected type: JSONArray, found: Integer
            {"LambdaConfigurations": true}                                                                 | #/NotificationConfiguration/LambdaConfigurations: expected type: JSONArray, found: Boolean
            {"QueueConfigurations": [{"Event": ["s3:ObjectCreated:*"], "Queue": "q"}]}                      | #/NotificationConfiguration/QueueConfigurations/0/Event: expected type: String, found: JSONArray
            {"EventBridgeConfiguration": {"EventBridgeEnabled": {"Ref": "Flag"}}}                           | #/NotificationConfiguration/EventBridgeConfiguration/EventBridgeEnabled: expected type: Boolean, found: JSONObject
            "not-a-configuration"                                                                          | #/NotificationConfiguration: expected type: JSONObject, found: String
            [{"QueueConfigurations": []}]                                                                  | #/NotificationConfiguration: expected type: JSONObject, found: JSONArray
            {"QueueConfigurations": ["s3:ObjectCreated:*"]}                                                 | #/NotificationConfiguration/QueueConfigurations/0: expected type: JSONObject, found: String
            {"QueueConfigurations": [{"Event": "e", "Queue": "q", "Filter": "prefix"}]}                     | #/NotificationConfiguration/QueueConfigurations/0/Filter: expected type: JSONObject, found: String
            {"QueueConfigurations": [{"Event": "e", "Queue": "q", "Filter": {"S3Key": []}}]}                | #/NotificationConfiguration/QueueConfigurations/0/Filter/S3Key: expected type: JSONObject, found: JSONArray
            {"QueueConfigurations": [{"Event": "e", "Queue": "q", "Filter": {"S3Key": {"Rules": ["x/"]}}}]} | #/NotificationConfiguration/QueueConfigurations/0/Filter/S3Key/Rules/0: expected type: JSONObject, found: String
            {"LambdaConfigurations": [{"Event": "e", "Function": "f", "Filter": {"S3Key": {"Rules": {"Name": "prefix", "Value": "x/"}}}}]} | #/NotificationConfiguration/LambdaConfigurations/0/Filter/S3Key/Rules: expected type: JSONArray, found: JSONObject
            """)
    void aMissingRequiredNotificationKeyFailsTheResource(String notificationConfiguration, String reason) {
        AwsException e = assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "b", "NotificationConfiguration": %s}
                """.formatted(notificationConfiguration)));

        assertEquals("Model validation failed (" + reason + ")", e.getMessage());
        verify(s3, never()).createBucket(anyString(), anyString());
        verify(s3, never()).putBucketNotificationConfiguration(anyString(), any());
    }

    private static final String REJECTED_QUEUE = """
            "NotificationConfiguration": {"QueueConfigurations": [
              {"Event": "s3:ObjectCreated:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:missing"}]}
            """;

    private void rejectDestinations() {
        doThrow(new AwsException("InvalidArgument", "Unable to validate the following destination configurations", 400))
                .when(s3).putBucketNotificationConfiguration(anyString(), any());
    }

    /**
     * A destination S3 cannot validate fails the resource instead of reporting CREATE_COMPLETE, and
     * the bucket the attempt created is deleted rather than orphaned. The resource is left without
     * an id, which is how Cloud Control tells a failed create from a successful one.
     */
    @Test
    void aRejectedDestinationFailsTheCreateAndDeletesTheBucketItCreated() {
        rejectDestinations();
        StackResource r = resource("Bucket", "AWS::S3::Bucket");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "b", "Tags": [{"Key": "k", "Value": "v"}], %s}
                """.formatted(REJECTED_QUEUE)), ctx));

        assertEquals("InvalidArgument", e.getErrorCode());
        verify(s3).createBucket("b", REGION);
        verify(s3).deleteBucket("b");
        verify(s3, never()).putBucketTagging(anyString(), any());
        assertEquals(null, r.getPhysicalId());
    }

    /** CreateBucket also answers in us-east-1 for a bucket the account already owns; that one stays. */
    @Test
    void aRejectedDestinationNeverDeletesABucketTheAttemptDidNotCreate() {
        rejectDestinations();
        when(s3.ownsBucket("b")).thenReturn(true);

        assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "b", %s}
                """.formatted(REJECTED_QUEUE)));

        verify(s3, never()).deleteBucket(anyString());
    }

    @Test
    void aBucketThatCannotBeDeletedAfterARejectionKeepsTheOriginalFailure() {
        rejectDestinations();
        AwsException deleteFailure = new AwsException("InternalError", "disk", 500);
        doThrow(deleteFailure).when(s3).deleteBucket("b");

        AwsException e = assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "b", %s}
                """.formatted(REJECTED_QUEUE)));

        assertEquals("InvalidArgument", e.getErrorCode());
        assertEquals(List.of(deleteFailure), List.of(e.getSuppressed()));
    }

    /** An update rejected before any property changed the bucket leaves the bucket as it was. */
    @Test
    void aRejectedUpdateLeavesTheBucketAsItWas() {
        rejectDestinations();
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "b", %s}
                """.formatted(REJECTED_QUEUE)), new ProvisionContext(ctx.engine(), REGION, "000000000000",
                "my-stack", "b", event -> { }, props("{\"BucketName\": \"b\"}"))));

        verify(s3, never()).deleteBucket(anyString());
        verify(s3, never()).putBucketNotificationConfiguration(anyString(), any(), eq(true));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    /** A replacing update creates a new bucket; rejected, that one is deleted and the original stays. */
    @Test
    void aRejectedReplacingUpdateDeletesOnlyTheReplacementBucket() {
        rejectDestinations();
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("old");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "new", %s}
                """.formatted(REJECTED_QUEUE)), new ProvisionContext(ctx.engine(), REGION, "000000000000",
                "my-stack", "old", event -> { }, props("{\"BucketName\": \"old\"}"))));

        verify(s3).createBucket("new", REGION);
        verify(s3).deleteBucket("new");
        verify(s3, never()).deleteBucket("old");
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    /** A CreateBucket that is itself rejected created nothing, so there is nothing to delete. */
    @Test
    void aRejectedCreateBucketLeavesNothingToUndo() {
        doThrow(new AwsException("InvalidBucketName", "The specified bucket is not valid.", 400))
                .when(s3).createBucket("new", REGION);
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("old");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "new"}
                """), new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "old",
                event -> { }, props("{\"BucketName\": \"old\"}"))));

        verify(s3, never()).deleteBucket(anyString());
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void anUpdateFailingModelValidationChangesNothing() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Enabled"},
                 "NotificationConfiguration": {"QueueConfigurations": [{"Event": "s3:ObjectCreated:*"}]}}
                """), new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b",
                event -> { }, props("{\"BucketName\": \"b\"}"))));

        verify(s3, never()).putBucketVersioning(anyString(), anyString());
        verify(s3, never()).putBucketNotificationConfiguration(anyString(), any());
    }

    private static NotificationConfiguration queueNotification(String queueName) {
        NotificationConfiguration config = new NotificationConfiguration();
        config.getQueueConfigurations().add(new QueueNotification("", "arn:aws:sqs:us-east-1:000000000000:" + queueName,
                List.of("s3:ObjectCreated:*"), List.of()));
        return config;
    }

    /** A later failure restores all changed bucket settings from the in-place update snapshot. */
    @Test
    void aLaterFailureRestoresTheBucketSnapshot() {
        NotificationConfiguration before = queueNotification("old");
        when(s3.getBucketNotificationConfiguration("b")).thenReturn(before);
        doThrow(new AwsException("MalformedXML", "bad", 400)).when(s3).putBucketVersioning("b", "Bogus");
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Bogus"},
                 "NotificationConfiguration": {"QueueConfigurations": [
                   {"Event": "s3:ObjectCreated:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:new"}]}}
                """), new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b",
                event -> { }, props("{\"BucketName\": \"b\"}"))));

        verify(s3).putBucketNotificationConfiguration(eq("b"), any());
        verify(s3).restoreBucketConfiguration("b", "snapshot");
        assertFalse(r.getAttributes().containsKey(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    /** A committed in-place update reports the snapshot cleanup done, so the engine drops the snapshot. */
    @Test
    void completingAnInPlaceUpdateClearsTheSnapshot() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");
        provisioner.provision(r, props("{\"BucketName\": \"b\", \"VersioningConfiguration\": {\"Status\": \"Enabled\"}}"),
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b", event -> { },
                        props("{\"BucketName\": \"b\"}")));
        assertTrue(r.getAttributes().containsKey(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR));

        assertEquals(new UpdateCleanupResult(true, true, null, 0, null), provisioner.completeUpdate(r));
        provisioner.clearUpdate(r);
        assertFalse(r.getAttributes().containsKey(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR));
    }

    /**
     * A later resource failing an update that changed the bucket in place restores the settings from
     * the snapshot, the engine calling the same hook a replacement rollback uses.
     */
    @Test
    void rollingBackAnInPlaceUpdateRestoresTheBucketSnapshot() {
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");
        provisioner.provision(r, props("{\"BucketName\": \"b\", \"VersioningConfiguration\": {\"Status\": \"Enabled\"}}"),
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b", event -> { },
                        props("{\"BucketName\": \"b\"}")));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(s3).restoreBucketConfiguration("b", "snapshot");
        assertFalse(r.getAttributes().containsKey(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aLaterFailureOnCreateDeletesTheBucketItCreated() {
        doThrow(new AwsException("MalformedXML", "bad", 400)).when(s3).putBucketVersioning("b", "Bogus");

        assertThrows(AwsException.class, () -> provisionBucket("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Bogus"}}
                """));

        verify(s3).deleteBucket("b");
    }

    /** An update whose own undo fails is reported as a rollback failure, not as rolled back. */
    @Test
    void anUndoThatFailsOnAnUpdateIsReportedAsARollbackFailure() {
        when(s3.getBucketNotificationConfiguration("b")).thenReturn(queueNotification("old"));
        doThrow(new AwsException("MalformedXML", "bad", 400)).when(s3).putBucketVersioning("b", "Bogus");
        doThrow(new AwsException("InternalError", "disk", 500))
                .when(s3).restoreBucketConfiguration("b", "snapshot");
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Bogus"},
                 "NotificationConfiguration": {"QueueConfigurations": [
                   {"Event": "s3:ObjectCreated:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:new"}]}}
                """), new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b",
                event -> { }, props("{\"BucketName\": \"b\"}"))));

        assertEquals("MalformedXML", e.getErrorCode());
        assertEquals("Could not restore bucket b: disk", r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aBucketItsCallerMayNotPutBackIsLeftToTheStack() {
        doThrow(new AwsException("MalformedXML", "bad", 400)).when(s3).putBucketVersioning("b", "Bogus");
        when(s3.snapshotBucketConfiguration("b")).thenReturn("snapshot", "changed");
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        ProvisionContexts.assertUndoIsLeftToTheStack(provisioner, r, props("""
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Bogus"}}
                """), update("{\"BucketName\": \"b\"}"),
                calls -> verify(s3, calls).restoreBucketConfiguration("b", "snapshot"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"BucketName\": \"b\", \"VersioningConfiguration\": {\"Status\": \"Bogus\"}}",
            "{\"BucketName\": \"b\", \"AccessControl\": \"Bogus\"}"})
    void aBucketThatIsAsItWasTakesNoUndo(String properties) {
        doThrow(new AwsException("MalformedXML", "bad", 400)).when(s3).putBucketVersioning("b", "Bogus");
        StackResource r = resource("Bucket", "AWS::S3::Bucket");
        r.setPhysicalId("b");

        ProvisionContexts.assertUndoIsNotAskedFor(provisioner, r, props(properties),
                update("{\"BucketName\": \"b\"}"));
    }

    private ProvisionContext update(String before) {
        return new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b", event -> { },
                props(before));
    }

    /** Each put sends a fresh s3:TestEvent to every queue and topic, so an unchanged one is not put again. */
    @Test
    void anUnchangedNotificationConfigurationIsNotPutAgain() {
        NotificationConfiguration current = new NotificationConfiguration();
        current.getQueueConfigurations().add(new QueueNotification("", "arn:aws:sqs:us-east-1:000000000000:q",
                List.of("s3:ObjectCreated:*"), List.of()));
        when(s3.getBucketNotificationConfiguration("b")).thenReturn(current);

        updateBucket("""
                {"BucketName": "b", "NotificationConfiguration": {"QueueConfigurations": [
                  {"Event": "s3:ObjectCreated:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:q"}]}}
                """, """
                {"BucketName": "b", "Tags": [{"Key": "k", "Value": "v"}],
                 "NotificationConfiguration": {"QueueConfigurations": [
                   {"Event": "s3:ObjectCreated:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:q"}]}}
                """);

        verify(s3, never()).putBucketNotificationConfiguration(anyString(), any());
    }

    /** An update that a destination rejects has changed nothing else on the bucket. */
    @Test
    void aRejectedDestinationFailsAnUpdateBeforeAnyOtherPropertyIsApplied() {
        doThrow(new AwsException("InvalidArgument", "Unable to validate the following destination configurations", 400))
                .when(s3).putBucketNotificationConfiguration(eq("b"), any());

        assertThrows(AwsException.class, () -> updateBucket("""
                {"BucketName": "b"}
                """, """
                {"BucketName": "b", "VersioningConfiguration": {"Status": "Enabled"},
                 "NotificationConfiguration": {"QueueConfigurations": [
                   {"Event": "s3:ObjectCreated:*", "Queue": "arn:aws:sqs:us-east-1:000000000000:missing"}]}}
                """));

        verify(s3, never()).putBucketVersioning(anyString(), anyString());
        verify(s3, never()).deleteBucketCors(anyString());
    }

    /**
     * primaryIdentifier in the registry schema is /properties/Bucket, so the bucket name is the
     * physical id. The type has no readOnlyProperties, so it has no Fn::GetAtt and the attribute
     * map stays empty.
     */
    @Test
    void aBucketPolicyIsIdentifiedByItsBucketAndHasNoGetAttAttributes() {
        StackResource r = resource("Policy", "AWS::S3::BucketPolicy");
        provisioner.provision(r, props("""
                {"Bucket": "b", "PolicyDocument": {"Version": "2012-10-17"}}
                """), ctx);

        assertEquals("b", r.getPhysicalId());
        // Only what the resource keeps for itself, none of it an attribute a template can read.
        assertTrue(r.getAttributes().keySet().stream().allMatch(key -> key.startsWith("__Floci")),
                r.getAttributes().toString());
    }

    private Map<String, String> bucketPolicyStore() {
        Map<String, String> held = new HashMap<>();
        storeBucketPolicies(held);
        doAnswer(i -> {
            held.remove(i.<String>getArgument(0));
            return null;
        }).when(s3).deleteBucketPolicy(anyString());
        when(s3.getBucketPolicy(anyString())).thenAnswer(i -> {
            String stored = held.get(i.<String>getArgument(0));
            if (stored == null) {
                throw new AwsException("NoSuchBucketPolicy", "The bucket policy does not exist", 404);
            }
            return stored;
        });
        return held;
    }

    /** PutBucketPolicy stores the policy it is given in {@code held}, whatever stub it had before. */
    private void storeBucketPolicies(Map<String, String> held) {
        doAnswer(i -> {
            held.put(i.getArgument(0), i.getArgument(1));
            return null;
        }).when(s3).putBucketPolicy(anyString(), anyString());
    }

    private StackResource provisionBucketPolicy(String logicalId, String version) {
        return provisionBucketPolicyOn(logicalId, "b", version);
    }

    private StackResource provisionBucketPolicyOn(String logicalId, String bucket, String version) {
        StackResource r = resource(logicalId, "AWS::S3::BucketPolicy");
        provisioner.provision(r, props("""
                {"Bucket": "%s", "PolicyDocument": {"Version": "%s"}}
                """.formatted(bucket, version)), ctx);
        return r;
    }

    /**
     * An update that moves a bucket from one policy resource to a new one writes the new resource first and
     * deletes the old one after, and that delete must not take the new policy off.
     */
    @Test
    void deletingABucketPolicyLeavesABucketThatNowHoldsAnotherResourcesPolicy() {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource replacement = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);

        provisioner.delete(old, REGION, List.of(replacement));

        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
        verify(s3, never()).deleteBucketPolicy("b");
        provisioner.delete(replacement, REGION);
        assertFalse(held.containsKey("b"));
    }

    /** PutBucketPolicy replaces the whole policy, so what the bucket holds is no longer the text the resource wrote. */
    @Test
    void deletingABucketPolicyClearsABucketAPutBucketPolicyEditedMeanwhile() {
        Map<String, String> held = bucketPolicyStore();
        StackResource r = provisionBucketPolicy("Policy", "2012-10-17");
        held.put("b", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"PutByHand\"}]}");

        provisioner.delete(r, REGION);

        assertFalse(held.containsKey("b"));
    }

    // Catches: a bucket that loses a policy edited by hand while the stack still has one for it.
    @Test
    void deletingABucketPolicyLeavesABucketThatWasEditedSinceWhileAPeerHasOneForIt() {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource other = provisionBucketPolicyBesides("OtherPolicy", "2012-10-17", old);
        String edited = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"PutByHand\"}]}";
        held.put("b", edited);

        provisioner.delete(old, REGION, List.of(other));
        assertEquals(edited, held.get("b"));

        provisioner.delete(other, REGION, List.of());
        assertFalse(held.containsKey("b"));
    }

    // Catches: the rollback of a policy for a bucket whose policy somebody had deleted, although the stack has one for
    // it, that fails as the delete of the policy applied last, or leaves what the failed operation wrote.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anUndoneBucketPolicyLeavesABucketWithoutOneAsItWas(boolean created) {
        Map<String, String> held = bucketPolicyStore();
        StackResource other = provisionBucketPolicy("OtherPolicy", "2008-10-17");
        held.remove("b");
        if (created) {
            StackResource added = provisionBucketPolicyBesides("AddedPolicy", "2012-10-17", other);
            UndoneCreates.undo(provisioner, added, other);
        } else {
            StackResource moved = provisionBucketPolicyOn("MovedPolicy", "a", "2012-10-17");
            repointBucketPolicy(moved, "b", "2015-01-01", other);
            assertFalse(provisioner.rollbackUpdate(moved, event -> { }, List.of(other)));
        }

        assertFalse(held.containsKey("b"));
    }

    @Test
    void deletingABucketPolicyClearsABucketNoPeerClaims() {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource peer = resource("OtherPolicy", "AWS::S3::BucketPolicy");
        provisioner.provision(peer, props("""
                {"Bucket": "other", "PolicyDocument": {"Version": "2012-10-17"}}
                """), ctx);

        provisioner.delete(old, REGION, List.of(peer));

        assertFalse(held.containsKey("b"));
        assertTrue(held.containsKey("other"));
    }

    @Test
    void deletingABucketPolicyClearsABucketStillHoldingWhatItWrote() {
        Map<String, String> held = bucketPolicyStore();
        StackResource r = provisionBucketPolicy("Policy", "2012-10-17");

        provisioner.delete(r, REGION);

        assertFalse(held.containsKey("b"));
        verify(s3).deleteBucketPolicy("b");
    }

    // Catches: a create that overwrites a policy the stack did not write, one that takes it over by writing none,
    // and a failed one that gives the bucket as its physical ID.
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"Bucket\": \"b\", \"PolicyDocument\": {\"Version\": \"2012-10-17\"}}",
            "{\"Bucket\": \"b\"}"})
    void aBucketPolicyIsRefusedForABucketThatHasOne(String properties) {
        Map<String, String> held = bucketPolicyStore();
        held.put("b", "{\"Version\":\"2008-10-17\"}");
        StackResource r = resource("Policy", "AWS::S3::BucketPolicy");

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props(properties), ctx));

        assertEquals("AlreadyExists", refused.getErrorCode());
        assertEquals("The bucket policy already exists on bucket b.", refused.getMessage());
        assertNull(r.getPhysicalId());
        assertEquals("{\"Version\":\"2008-10-17\"}", held.get("b"));
    }

    // Catches: a policy taken for that of another resource of the stack because that resource once wrote one.
    @Test
    void aBucketPolicyIsRefusedForABucketWhosePolicyWasEditedSinceAPeerWroteIt() {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        String edited = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"PutByHand\"}]}";
        held.put("b", edited);

        assertThrows(AwsException.class, () -> provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old));

        assertEquals(edited, held.get("b"));
    }

    /** The policy resource the stack creates while {@code peers}, its other policy resources, are in the stack. */
    private StackResource provisionBucketPolicyBesides(String logicalId, String version, StackResource... peers) {
        when(ctx.engine().attributesOfOtherResources(anyString()))
                .thenReturn(Arrays.stream(peers).map(StackResource::getAttributes).toList());
        try {
            return provisionBucketPolicy(logicalId, version);
        } finally {
            when(ctx.engine().attributesOfOtherResources(anyString())).thenReturn(List.of());
        }
    }

    /**
     * An update moves a bucket's policy to a new resource, which writes over the old resource's policy, and then
     * fails. The old resource was not touched by the update, so the bucket has to hold its policy again.
     */
    @Test
    void anUndoneBucketPolicyCreatePutsBackThePolicyAnotherResourceHadWrittenToTheBucket() {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);

        UndoneCreates.undo(provisioner, moved, old);

        // Catches: a rollback of the new resource's create that takes the policy off the bucket altogether, as the
        // bucket holds what the new resource wrote, so the old resource, which the update never touched, has lost
        // the policy it wrote, a Deny in it too.
        assertEquals("{\"Version\":\"2008-10-17\"}", held.get("b"));
    }

    @Test
    void anUndoneBucketPolicyCreateLeavesAPolicyAnotherResourceWroteAfterIt() {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);
        StackResource later = provisionBucketPolicyBesides("LaterPolicy", "2015-01-01", moved);

        UndoneCreates.undo(provisioner, moved, old, later);

        // Catches: an undo that puts the old policy back over the one a third resource of the stack wrote to the
        // bucket after the create, as the create is no longer what the bucket holds.
        assertEquals("{\"Version\":\"2015-01-01\"}", held.get("b"));
    }

    @Test
    void anUndoneBucketPolicyCreateThatCannotPutAPolicyBackKeepsItForARetry() {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(s3).putBucketPolicy("b", "{\"Version\":\"2008-10-17\"}");

        AwsException failure = assertThrows(AwsException.class, () -> UndoneCreates.undo(provisioner, moved, old));
        storeBucketPolicies(held);
        UndoneCreates.undo(provisioner, moved, old);

        // Catches: an undo that forgot what the create had overwritten once one restore failed, so the retry took
        // the policy off instead.
        assertEquals("AccessDenied", failure.getErrorCode());
        assertEquals("{\"Version\":\"2008-10-17\"}", held.get("b"));
    }

    @Test
    void anUndoneBucketPolicyCreateOfABucketThatIsGoneLeavesTheDeleteToTolerateIt() {
        bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);
        when(s3.getBucketPolicy("b")).thenThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404));

        assertDoesNotThrow(() -> UndoneCreates.undo(provisioner, moved, old));

        verify(s3, never()).deleteBucketPolicy("b");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFinishedUpdateDoesNotKeepWhatABucketPolicyCreateOverwrote(boolean committed) {
        Map<String, String> held = bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);
        if (committed) {
            provisioner.completeUpdate(moved, List.of(old));
        } else {
            provisioner.clearUpdate(moved);
        }

        // Catches: a resource that keeps the old policy of a finished update, which a later undo would put back over
        // the policy the stack has now.
        assertFalse(provisioner.undoTakeover(moved, REGION));
        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
    }

    /**
     * The update that points {@code r}, a policy resource of the stack, at {@code bucket} while {@code peers}, its
     * other policy resources, are in the stack. The dispatcher records the replacement of this type, so it is recorded here.
     */
    private void repointBucketPolicy(StackResource r, String bucket, String version, StackResource... peers) {
        Map<String, String> before = new HashMap<>(r.getAttributes());
        ProvisionContext update = new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack",
                r.getPhysicalId());
        when(ctx.engine().attributesOfOtherResources(anyString()))
                .thenReturn(Arrays.stream(peers).map(StackResource::getAttributes).toList());
        try {
            provisioner.provision(r, props("""
                    {"Bucket": "%s", "PolicyDocument": {"Version": "%s"}}
                    """.formatted(bucket, version)), update);
            ReplacementCleanup.record(r, update, before);
        } finally {
            when(ctx.engine().attributesOfOtherResources(anyString())).thenReturn(List.of());
        }
    }

    /**
     * An update repoints a policy resource at a bucket whose policy another resource of the stack wrote, and then
     * fails. The other resource was not touched by the update, so the bucket has to hold its policy again.
     */
    @Test
    void aRolledBackBucketPolicyUpdateThatMovedItPutsBackThePolicyAnotherResourceHadWrittenToTheBucket() {
        Map<String, String> held = bucketPolicyStore();
        StackResource other = provisionBucketPolicy("OtherPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyOn("MovedPolicy", "a", "2012-10-17");
        repointBucketPolicy(moved, "b", "2015-01-01", other);

        assertFalse(provisioner.rollbackUpdate(moved, event -> { }, List.of(other)));

        // Catches: a rollback of the move that takes the policy off the bucket the update moved the resource to, as
        // the bucket holds what the update wrote, so the other resource, which the update never touched, has lost the
        // policy it wrote, a Deny in it too.
        assertEquals("{\"Version\":\"2008-10-17\"}", held.get("b"));
        assertEquals("a", moved.getPhysicalId());
    }

    @Test
    void aRolledBackBucketPolicyUpdateThatMovedItLeavesAPolicyAnotherResourceWroteAfterIt() {
        Map<String, String> held = bucketPolicyStore();
        StackResource other = provisionBucketPolicy("OtherPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyOn("MovedPolicy", "a", "2012-10-17");
        repointBucketPolicy(moved, "b", "2015-01-01", other);
        StackResource later = provisionBucketPolicyBesides("LaterPolicy", "2017-01-01", moved);

        provisioner.rollbackUpdate(moved, event -> { }, List.of(other, later));

        // Catches: a rollback that puts the other resource's policy back over the one a third resource of the stack
        // wrote to the bucket after the update, as the update is no longer what the bucket holds.
        assertEquals("{\"Version\":\"2017-01-01\"}", held.get("b"));
    }

    // Catches: the delete of the policy applied last that leaves the bucket of the stack's other policy without one.
    @Test
    void theBucketPolicyAppliedLastIsNotDeletedWhileAPeerHasOneForTheBucket() {
        Map<String, String> held = bucketPolicyStore();
        StackResource older = provisionBucketPolicy("OlderPolicy", "2008-10-17");
        StackResource last = provisionBucketPolicyBesides("LastPolicy", "2012-10-17", older);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.delete(last, REGION, List.of(older)));

        assertTrue(CfnExceptions.isLastAppliedPolicy(refused), refused.getMessage());
        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
        provisioner.delete(older, REGION, List.of(last));
        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
        provisioner.delete(last, REGION, List.of());
        assertFalse(held.containsKey("b"));
    }

    // Catches: an update of the older policy that changes nothing in it and still writes it over the newer one.
    @Test
    void anUnchangedBucketPolicyIsNotWrittenOverThePolicyOfAPeer() {
        Map<String, String> held = bucketPolicyStore();
        StackResource older = provisionBucketPolicy("OlderPolicy", "2008-10-17");
        StackResource last = provisionBucketPolicyBesides("LastPolicy", "2012-10-17", older);

        repointBucketPolicy(older, "b", "2008-10-17", last);

        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
        assertTrue(provisioner.rollbackUpdate(older, event -> { }, List.of(last)));
        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
    }

    // Catches: a rolled back update of the older policy that leaves its text on the bucket, or has the stack write its
    // previous text, and one after which the resource claims a policy it no longer has.
    @Test
    void aRolledBackBucketPolicyUpdatePutsBackThePolicyAPeerHadWrittenSince() {
        Map<String, String> held = bucketPolicyStore();
        StackResource older = provisionBucketPolicy("OlderPolicy", "2008-10-17");
        StackResource last = provisionBucketPolicyBesides("LastPolicy", "2012-10-17", older);
        Map<String, String> before = Map.copyOf(older.getAttributes());
        repointBucketPolicy(older, "b", "2015-01-01", last);
        assertEquals("{\"Version\":\"2015-01-01\"}", held.get("b"));

        assertTrue(provisioner.rollbackUpdate(older, event -> { }, List.of(last)));

        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
        assertEquals(before, older.getAttributes());
    }

    // Catches: a rollback that takes the text the update wrote for the peer's, as the peer has the same, and so leaves
    // it on the bucket.
    @Test
    void aRolledBackBucketPolicyUpdateToThePolicyOfAPeerPutsBackItsOwn() {
        Map<String, String> held = bucketPolicyStore();
        StackResource older = provisionBucketPolicy("OlderPolicy", "2008-10-17");
        StackResource last = provisionBucketPolicyBesides("LastPolicy", "2012-10-17", older);
        repointBucketPolicy(last, "b", "2008-10-17", older);

        assertTrue(provisioner.rollbackUpdate(last, event -> { }, List.of(older)));
        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
    }

    // Catches: a policy written over that of a peer in an earlier update taken for one the rollback failed to undo, so
    // the rollback of the peer's create takes it off.
    @Test
    void anUndoneBucketPolicyCreateLeavesThePolicyAPeerHadBeforeIt() {
        Map<String, String> held = bucketPolicyStore();
        StackResource older = provisionBucketPolicy("OlderPolicy", "2008-10-17");
        StackResource last = provisionBucketPolicyBesides("LastPolicy", "2012-10-17", older);
        StackResource created = provisionBucketPolicyBesides("NewPolicy", "2008-10-17", older, last);

        UndoneCreates.undo(provisioner, created, older, last);

        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
    }

    // Catches: the update that moves the policy applied last failing, or taking the policy off the bucket it leaves,
    // while a peer has one for that bucket.
    @Test
    void aBucketPolicyThatMovesLeavesTheBucketOfAPeerAsItIs() {
        Map<String, String> held = bucketPolicyStore();
        StackResource older = provisionBucketPolicy("OlderPolicy", "2008-10-17");
        StackResource moved = provisionBucketPolicyBesides("MovedPolicy", "2012-10-17", older);
        repointBucketPolicy(moved, "a", "2015-01-01", older);

        assertTrue(provisioner.completeUpdate(moved, List.of(older)).complete());

        assertEquals(Map.of("a", "{\"Version\":\"2015-01-01\"}", "b", "{\"Version\":\"2012-10-17\"}"), held);
        provisioner.delete(older, REGION, List.of(moved));
        assertEquals(Set.of("a"), held.keySet());
    }

    // Catches: a new policy refused for the bucket another one leaves in the same update, whose policy is still there.
    @Test
    void aBucketPolicyIsWrittenOverTheOneThatLeavesTheBucketInTheSameUpdate() {
        Map<String, String> held = bucketPolicyStore();
        StackResource moved = provisionBucketPolicy("MovedPolicy", "2008-10-17");
        repointBucketPolicy(moved, "a", "2008-10-17");

        StackResource next = provisionBucketPolicyBesides("NextPolicy", "2012-10-17", moved);
        assertTrue(provisioner.completeUpdate(moved, List.of(next)).complete());

        assertEquals("{\"Version\":\"2012-10-17\"}", held.get("b"));
        held.put("b", "{\"Version\":\"2008-10-17\"}");
        assertThrows(AwsException.class, () -> provisionBucketPolicyBesides("LaterPolicy", "2015-01-01", moved),
                "the moved policy claims its former bucket only while the update runs");
    }

    /** A resource stored before claims were kept, and a peer stored like it, have nothing to compare: clear as always. */
    @Test
    void aBucketPolicyFromBeforeItsClaimsClearsItsBucketWhateverItHolds() {
        Map<String, String> held = bucketPolicyStore();
        held.put("b", "{\"Version\":\"2012-10-17\"}");
        StackResource legacy = resource("Policy", "AWS::S3::BucketPolicy");
        legacy.setPhysicalId("b");
        StackResource legacyPeer = resource("Peer", "AWS::S3::BucketPolicy");
        legacyPeer.setPhysicalId("b");

        provisioner.delete(legacy, REGION, List.of(legacyPeer));

        assertFalse(held.containsKey("b"));
    }

    @Test
    void deletingABucketPolicyOfAVanishedBucketIsToleratedWhileAPeerClaimsIt() {
        bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource peer = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);
        when(s3.getBucketPolicy("b")).thenThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404));

        assertDoesNotThrow(() -> provisioner.delete(old, REGION, List.of(peer)));

        verify(s3, never()).deleteBucketPolicy("b");
    }

    /** A bucket another account owns is refused before the policy is written, and the stack reports it. */
    @Test
    void aBucketPolicyIsNotWrittenOnABucketAnotherAccountOwns() {
        doThrow(methodNotAllowed()).when(s3).requireBucketOwnedByRequestAccount("b", "PutBucketPolicy");

        AwsException refused = assertThrows(AwsException.class, () -> provisionBucketPolicy("Policy", "2012-10-17"));

        assertEquals("MethodNotAllowed", refused.getErrorCode());
        verify(s3, never()).getBucketPolicy(anyString());
        verify(s3, never()).putBucketPolicy(anyString(), anyString());
    }

    @Test
    void aBucketPolicyIsNotClearedOnABucketAnotherAccountOwns() {
        bucketPolicyStore();
        StackResource old = provisionBucketPolicy("OldPolicy", "2008-10-17");
        StackResource peer = provisionBucketPolicyBesides("NewPolicy", "2012-10-17", old);
        doThrow(methodNotAllowed()).when(s3).requireBucketOwnedByRequestAccount("b", "DeleteBucketPolicy");
        clearInvocations(s3);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.delete(old, REGION, List.of(peer)));

        assertEquals("MethodNotAllowed", refused.getErrorCode());
        verify(s3, never()).getBucketPolicy("b");
        verify(s3, never()).deleteBucketPolicy("b");
    }

    /** The delete of a replaced policy, by its bucket's name alone, asks the same before it clears the bucket. */
    @Test
    void aReplacedBucketPolicyIsNotClearedOnABucketAnotherAccountOwns() {
        doThrow(methodNotAllowed()).when(s3).requireBucketOwnedByRequestAccount("b", "DeleteBucketPolicy");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::S3::BucketPolicy", "b", REGION));

        assertEquals("MethodNotAllowed", refused.getErrorCode());
        verify(s3, never()).deleteBucketPolicy("b");
    }

    @Test
    void aBucketPolicyOfTheStacksOwnAccountIsAskedAboutBeforeItIsWrittenAndCleared() {
        StackResource r = provisionBucketPolicy("Policy", "2012-10-17");

        provisioner.delete(r, REGION);

        InOrder order = inOrder(s3);
        order.verify(s3).requireBucketOwnedByRequestAccount("b", "PutBucketPolicy");
        order.verify(s3).putBucketPolicy(eq("b"), anyString());
        order.verify(s3).requireBucketOwnedByRequestAccount("b", "DeleteBucketPolicy");
        order.verify(s3).deleteBucketPolicy("b");
    }

    private static AwsException methodNotAllowed() {
        return new AwsException("MethodNotAllowed", "The specified method is not allowed against this resource.",
                405);
    }

    @Test
    void aBucketPolicyIntrinsicReturningJsonTextIsNotEncodedTwice() {
        JsonNode document = props("""
                {"Fn::Sub": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[]}"}
                """);
        String resolved = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        when(ctx.engine().resolveNode(document)).thenReturn(MAPPER.getNodeFactory().textNode(resolved));
        JsonNode properties = MAPPER.createObjectNode().put("Bucket", "b").set("PolicyDocument", document);

        provisioner.provision(resource("Policy", "AWS::S3::BucketPolicy"), properties, ctx);

        verify(s3).putBucketPolicy("b", resolved);
    }

    /**
     * provision runs again on every UpdateStack. The id follows the bucket, which is create-only,
     * so an unchanged policy keeps its id and does not look like a replaced resource.
     */
    @Test
    void aBucketPolicyKeepsItsIdAcrossUpdates() {
        StackResource r = resource("Policy", "AWS::S3::BucketPolicy");
        r.setPhysicalId("b");
        provisioner.provision(r, props("""
                {"Bucket": "b", "PolicyDocument": {"Version": "2012-10-17"}}
                """),
                new ProvisionContext(ctx.engine(), REGION, "000000000000", "my-stack", "b"));

        assertEquals("b", r.getPhysicalId());
    }

    @Test
    void deletingABucketReachesTheService() {
        provisioner.delete("AWS::S3::Bucket", "b", REGION);

        verify(s3).deleteBucket("b");
        verify(s3, never()).deleteBucketPolicy(anyString());
    }

    /** A bucket already gone is treated as deleted, not as a failure. */
    @Test
    void deletingAnAlreadyGoneBucketIsTolerated() {
        doThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404))
                .when(s3).deleteBucket("gone");

        assertDoesNotThrow(() -> provisioner.delete("AWS::S3::Bucket", "gone", REGION));

        verify(s3).deleteBucket("gone");
    }

    /**
     * A non-empty bucket cannot be deleted, and that failure has to reach the stack so it reports
     * DELETE_FAILED rather than a clean deletion over a bucket that is still there.
     */
    @Test
    void deletingANonEmptyBucketPropagatesBucketNotEmpty() {
        doThrow(new AwsException("BucketNotEmpty", "The bucket you tried to delete is not empty.", 409))
                .when(s3).deleteBucket("b");

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::S3::Bucket", "b", REGION));

        assertEquals("BucketNotEmpty", e.getErrorCode());
    }

    @Test
    void deletingABucketPolicyClearsItFromTheBucketAndLeavesTheBucket() {
        provisioner.delete("AWS::S3::BucketPolicy", "b", REGION);

        verify(s3).deleteBucketPolicy("b");
        verify(s3, never()).deleteBucket(anyString());
    }

    /** The bucket in the same stack may be deleted first, leaving no policy to clear. */
    @Test
    void deletingTheBucketPolicyOfAVanishedBucketIsTolerated() {
        doThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404))
                .when(s3).deleteBucketPolicy("gone");

        provisioner.delete("AWS::S3::BucketPolicy", "gone", REGION);

        verify(s3).deleteBucketPolicy("gone");
    }

    @Test
    void aBucketPolicyDeleteThatFailsForAnyOtherReasonPropagates() {
        doThrow(new AwsException("AccessDenied", "nope", 403)).when(s3).deleteBucketPolicy("b");

        assertThrows(AwsException.class, () -> provisioner.delete("AWS::S3::BucketPolicy", "b", REGION));
    }
}
