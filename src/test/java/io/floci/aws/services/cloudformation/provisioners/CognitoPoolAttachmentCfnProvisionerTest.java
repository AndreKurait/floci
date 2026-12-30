package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a template declares for a user pool or an app client, provisioned into a real Cognito service. */
class CognitoPoolAttachmentCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String LOGIN = "ManagedLoginBranding";
    private static final String LOGS = "LogDeliveryConfiguration";
    private static final String RISK = "UserPoolRiskConfigurationAttachment";
    private static final String CLASSIC = "UserPoolUICustomizationAttachment";
    /** Properties that each type takes, beside its user pool and client. */
    private static final Map<String, String> VALID = Map.of(
            LOGIN, "\"UseCognitoProvidedValues\":true",
            LOGS, "\"LogConfigurations\":[{\"EventSource\":\"userNotification\",\"LogLevel\":\"ERROR\","
                    + "\"S3Configuration\":{\"BucketArn\":\"arn:one\"}}]",
            RISK, "\"RiskExceptionConfiguration\":{\"BlockedIPRangeList\":[\"192.0.2.0/24\"]}",
            CLASSIC, "\"CSS\":\".logo-customizable {max-width: 60%;}\"");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** A user pool with a sign-in domain and an app client. */
    private record Owner(String pool, String client) {
    }

    private CognitoService cognito;
    private Owner owner;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn("http://cognito.test");
        cognito = new CognitoService(new InMemoryStorageFactory(ACCOUNT), config, new RegionResolver(REGION, ACCOUNT),
                null, mock(AcmService.class), null, null, null, Clock.systemUTC(), null, null, null);
        owner = owner("one");
        cognito.createUserPoolDomain("one", owner.pool(), null, null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ManagedLoginBranding | "UseCognitoProvidedValues":"true" | "Settings":{"form":{"round":4}},\
            "Assets":[{"Category":"FORM_LOGO","ColorMode":"LIGHT","Extension":"PNG","Bytes":"AAAA"}] \
            | {"useCognitoProvidedValues":true,"assets":[]} \
            | {"useCognitoProvidedValues":false,"settings":{"form":{"round":4}},\
            "assets":[{"Category":"FORM_LOGO","ColorMode":"LIGHT","Extension":"PNG","Bytes":"AAAA"}]}
            LogDeliveryConfiguration | "LogConfigurations":[{"LogLevel":"ERROR","EventSource":"userNotification",\
            "CloudWatchLogsConfiguration":{"LogGroupArn":"arn:one"}}] | "LogConfigurations":[] \
            | [{"LogLevel":"ERROR","EventSource":"userNotification",\
            "CloudWatchLogsConfiguration":{"LogGroupArn":"arn:one"}}] | []
            UserPoolRiskConfigurationAttachment \
            | "RiskExceptionConfiguration":{"BlockedIPRangeList":["192.0.2.0/24"]} \
            | "CompromisedCredentialsRiskConfiguration":{"Actions":{"EventAction":"BLOCK"}} \
            | {"exceptions":{"blockedIpRanges":["192.0.2.0/24"],"skippedIpRanges":null}} \
            | {"compromisedCredentials":{"Actions":{"EventAction":"BLOCK"}}}
            UserPoolUICustomizationAttachment | "CSS":".logo-customizable {max-width: 60%;}" | "CSS":"" \
            | {"css":".logo-customizable {max-width: 60%;}"} | {}
            """)
    void anUpdateSetsTheWholeAndItsRollbackPutsItBack(String type, String old, String changed, String before,
                                                      String after) {
        StackResource created = provisioned(type, owner, old);
        JsonNode held = held(type, owner);
        assertEquals(before, state(held));

        StackResource updated = updated(created, owner, changed);

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals(after, state(held(type, owner)));

        provisioner(type).rollbackUpdate(updated);

        assertEquals(held, held(type, owner));
        assertEquals(created.getAttributes(), updated.getAttributes());
    }

    @ParameterizedTest
    @ValueSource(strings = {LOGIN, LOGS, RISK, CLASSIC})
    void anotherUserPoolReplacesItAndWhatIsGoneIsDeleted(String type) {
        Owner other = owner("two");
        cognito.createUserPoolDomain("two", other.pool(), null, null);
        StackResource created = provisioned(type, owner, VALID.get(type));
        String before = state(held(type, owner));

        StackResource moved = updated(created, other, VALID.get(type));
        assertEquals(before, state(held(type, owner)), "the old one stays until the update commits");
        assertEquals(before, state(held(type, other)));
        provisioner(type).completeUpdate(moved);
        assertNothing(type, owner);

        provisioner(type).delete(moved, REGION);
        assertNothing(type, other);
        cognito.deleteUserPoolDomain("two", other.pool());
        cognito.deleteUserPool(other.pool());
        provisioner(type).delete(moved, REGION);
    }

    @ParameterizedTest
    @ValueSource(strings = {LOGIN, LOGS, RISK, CLASSIC})
    void whatIsThereAlreadyIsRefusedAndKept(String type) {
        String id = provisioned(type, owner, VALID.get(type)).getPhysicalId();
        JsonNode held = held(type, owner);

        if (LOGIN.equals(type)) {
            AwsRefusals.assertRefused("ManagedLoginBrandingExistsException",
                    "A ManagedLoginBranding already exists for client " + owner.client(),
                    () -> provisioned(type, owner, VALID.get(type)));
        } else {
            assertEquals(LOGS.equals(type) ? owner.pool() : owner.pool() + "|" + owner.client(), id);
            AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::Cognito::" + type
                    + "' with identifier '" + id + "' already exists.",
                    () -> provisioned(type, owner, VALID.get(type)));
        }

        assertEquals(held, held(type, owner));
    }

    /** The two attachment types have no read-only property. */
    @ParameterizedTest
    @CsvSource({LOGIN + ",ManagedLoginBrandingId", LOGS + ",Id"})
    void aTemplateThatSetsAReadOnlyPropertyChangesNothing(String type, String property) {
        AwsRefusals.assertRefused("InvalidRequest",
                property + " is a ReadOnly property which cannot be specified in the template",
                () -> provisioned(type, owner, VALID.get(type) + ",\"" + property
                        + "\":\"11111111-2222-4333-8444-555555555555\""));

        assertNothing(type, owner);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ManagedLoginBranding | "UseCognitoProvidedValues":false \
            | useCognitoProvidedValues or settings should be specified (but not both)
            LogDeliveryConfiguration | "LogConfigurations":[{"EventSource":"userNotification","LogLevel":"ERROR"}] \
            | Request validation Failed. Following event sources in request have no destination: [userNotification].
            UserPoolRiskConfigurationAttachment | "RiskExceptionConfiguration":{"BlockedIPRangeList":["office"]} \
            | BlockedIPRangeList has office, which is not an IP address range in CIDR notation.
            """)
    void whatCognitoRefusesChangesNothing(String type, String properties, String message) {
        AwsRefusals.assertRefused("InvalidParameterException", message, () -> provisioned(type, owner, properties));
        assertNothing(type, owner);

        StackResource created = provisioned(type, owner, VALID.get(type));
        JsonNode held = held(type, owner);
        StackResource refused = updated(created, owner, properties);

        assertEquals("CREATE_FAILED", refused.getStatus());
        provisioner(type).rollbackUpdate(refused);
        assertEquals(held, held(type, owner));
    }

    /** A stack from before these types had a provisioner names nothing. */
    @ParameterizedTest
    @ValueSource(strings = {LOGIN, LOGS, RISK, CLASSIC})
    void aStubGetsItsSettingAndLeavesNothingToDelete(String type) {
        StackResource stub = resource(type);
        stub.getAttributes().put("Arn", "arn:aws:stub:::Logical");
        stub.setPhysicalId("Logical-0123abcd");
        provisioner(type).delete(stub, REGION);

        StackResource updated = updated(stub, owner, VALID.get(type));

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        provisioner(type).delete(updated, REGION);
        assertNothing(type, owner);
    }

    private Owner owner(String name) {
        String pool = cognito.createUserPool(Map.of("PoolName", name), REGION).getId();
        return new Owner(pool, cognito.createUserPoolClient(pool, name, false, false, List.of(), List.of())
                .getClientId());
    }

    /** What Cognito holds for the pool or client, a JSON null for nothing. */
    private JsonNode held(String type, Owner of) {
        return MAPPER.valueToTree(switch (type) {
            case LOGIN -> cognito.describeUserPoolClient(of.pool(), of.client()).getManagedLoginBranding();
            case LOGS -> cognito.getLogDeliveryConfiguration(of.pool()).getLogConfigurations();
            case RISK -> cognito.describeUserPoolClient(of.pool(), of.client()).getRiskConfiguration();
            default -> cognito.describeUserPoolClient(of.pool(), of.client()).getUiCustomization();
        });
    }

    /** {@code held} without its times and ids, and without the members that are not set. */
    private static String state(JsonNode held) {
        if (held instanceof ObjectNode settings) {
            settings = settings.deepCopy();
            settings.remove(List.of("creationDate", "lastModifiedDate", "cssVersion", "userPoolId",
                    "managedLoginBrandingId"));
            settings.removeNulls();
            return settings.toString();
        }
        return held.toString();
    }

    private void assertNothing(String type, Owner of) {
        assertEquals(LOGS.equals(type) ? "[]" : "null", held(type, of).toString());
    }

    private CfnResourceProvisioner provisioner(String type) {
        return LOGIN.equals(type) ? new CognitoManagedLoginBrandingCfnProvisioner(cognito)
                : new CognitoPoolAttachmentCfnProvisioner(cognito);
    }

    private static StackResource resource(String type) {
        StackResource r = new StackResource();
        r.setLogicalId("Logical");
        r.setResourceType("AWS::Cognito::" + type);
        return r;
    }

    private static JsonNode properties(String type, Owner of, String more) {
        return ProvisionContexts.json("{\"UserPoolId\":\"" + of.pool() + "\","
                + (LOGS.equals(type) ? "" : "\"ClientId\":\"" + of.client() + "\",") + more + "}");
    }

    private StackResource provisioned(String type, Owner of, String more) {
        StackResource r = resource(type);
        provisioner(type).provision(r, properties(type, of, more), ProvisionContexts.standalone(null, null));
        return r;
    }

    /** An update from the properties {@link #VALID} has for {@link #owner}. */
    private StackResource updated(StackResource current, Owner to, String more) {
        String type = current.getResourceType().substring("AWS::Cognito::".length());
        return ProvisionContexts.provisionUpdate(provisioner(type), current, properties(type, to, more),
                ProvisionContexts.standalone(current.getPhysicalId(), properties(type, owner, VALID.get(type))));
    }
}
