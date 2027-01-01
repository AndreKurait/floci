package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.IamServiceLinkedRoleCfnProvisioner;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::IAM::ServiceLinkedRole} through the resource dispatcher, on a real IAM service. A template's
 * {@code AWSServiceName} reaches {@code CreateServiceLinkedRole} without the query check the API runs on the member,
 * so the action holds it to the member's pattern itself: a name the API refuses fails the resource with the same
 * {@code ValidationError}, and no role is made with it in the path or the trust policy.
 */
class CloudFormationServiceLinkedRoleProvisionerTest {

    private static final String ACCOUNT_ID = "123456789012";
    private static final String PATTERN_VIOLATION = "1 validation error detected: Value at 'aWSServiceName' failed to "
            + "satisfy constraint: Member must satisfy regular expression pattern: [\\w+=,.@-]+";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private IamService iamService;
    private CfnResourceDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        iamService = IamServiceTestHelper.iamServiceWithUserPolicy("AKIAEXAMPLEKEY000001", "secret", "deployer",
                "{\"Version\":\"2012-10-17\",\"Statement\":[]}");
        dispatcher = CfnProvisionerFixture.builder()
                .iam(iamService)
                .objectMapper(mapper)
                .provisioners(new IamServiceLinkedRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(iamService)))
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"guardduty.amazonaws.com\"},\"AWS\":\"*", "a\"b.amazonaws.com", "a/b.amazonaws.com"})
    void anAwsServiceNameTheApiRefusesFailsTheResourceAndMakesNoRole(String serviceName) {
        StackResource result = provision(serviceName);

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals(PATTERN_VIOLATION, result.getStatusReason());
        assertTrue(iamService.listRoles("/").isEmpty(), "no role is made for a refused name");
    }

    @Test
    void aValidAwsServiceNameMakesARoleTrustingTheServiceAlone() throws Exception {
        StackResource result = provision("guardduty.amazonaws.com");

        assertEquals("CREATE_COMPLETE", result.getStatus());
        assertEquals("AWSServiceRoleForAmazonGuardDuty", result.getPhysicalId());
        IamRole role = iamService.getRole("AWSServiceRoleForAmazonGuardDuty");
        assertEquals("/aws-service-role/guardduty.amazonaws.com/", role.getPath());
        JsonNode statements = mapper.readTree(role.getAssumeRolePolicyDocument()).path("Statement");
        assertEquals(1, statements.size());
        assertEquals(List.of("Service"), List.copyOf(statements.get(0).path("Principal").propertyNames()));
        assertEquals(mapper.createArrayNode().add("guardduty.amazonaws.com"),
                statements.get(0).path("Principal").path("Service"));
    }

    /**
     * A template reaches the same reservation the API does: a principal no row covers, whose derived name and suffix
     * spell another service's role ignoring case, fails the resource, and the service can still make its own role.
     */
    @Test
    void aNameAnotherServiceHoldsFailsTheResourceAndMakesNoRole() {
        StackResource result = provision("amazonssm.amazonaws.com", "AccountDiscovery");

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("Service role name AWSServiceRoleForAmazonssm_AccountDiscovery is reserved for the service-linked "
                + "role of accountdiscovery.ssm.amazonaws.com, please try a different suffix.", result.getStatusReason());
        assertTrue(iamService.listRoles("/").isEmpty(), "no role is made under a name another service holds");
        assertEquals("AWSServiceRoleForAmazonSSM_AccountDiscovery",
                iamService.ensureServiceLinkedRole("accountdiscovery.ssm.amazonaws.com", null, null).getRoleName());
    }

    private StackResource provision(String serviceName) {
        return provision(serviceName, null);
    }

    private StackResource provision(String serviceName, String customSuffix) {
        ObjectNode props = mapper.createObjectNode().put("AWSServiceName", serviceName);
        if (customSuffix != null) {
            props.put("CustomSuffix", customSuffix);
        }
        return dispatcher.provision("Linked", "AWS::IAM::ServiceLinkedRole", props, engine(),
                "us-east-1", ACCOUNT_ID, "slr-stack", null, Map.of());
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine(
                ACCOUNT_ID, "us-east-1", "slr-stack", "stack/id",
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }
}
