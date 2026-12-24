package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.ServiceRoleAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ServiceRoleAuthorizerTest {
    private static final String ACCOUNT_ID = "123456789012";
    private static final String OTHER_ACCOUNT_ID = "210987654321";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT_ID + ":role/service-role";
    private static final String RESOURCE = "arn:aws:s3:::my-bucket";
    private static final String SERVICE_PRINCIPAL = "events.amazonaws.com";
    private static final String SOURCE_ARN = "arn:aws:events:us-east-1:" + ACCOUNT_ID + ":rule/trigger";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String ALLOW = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Action":"s3:PutObject","Resource":"*"}]}""";
    private static final Permission PERMISSION = new Permission("s3:PutObject", RESOURCE);

    private EmulatorConfig config;
    private IamService iamService;
    private ScpProvider scps;
    private ServiceRoleAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        iamService = mock(IamService.class);

        scps = mock(ScpProvider.class);
        when(iamService.effectiveScpLevels(anyString())).thenAnswer(inv -> scps.effectiveScpLevels(inv.getArgument(0)));
        authorizer = withBucket(null, null);
    }

    private IamRole role(String trust, String... policies) {
        IamRole role = new IamRole("id", "service-role", "/", ROLE_ARN, trust);
        when(iamService.findRole(ACCOUNT_ID, "service-role")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of(policies)));
        return role;
    }

    @Test
    void trustedRoleWithPermissionsIsAllowed() {
        role(TRUST, ALLOW);

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
    }

    @Test
    void aGrantOnSecureTransportAdmitsAServicesCallAsTheRole() {
        role(TRUST, "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"s3:PutObject\",\"Resource\":\"*\","
                + "\"Condition\":{\"Bool\":{\"aws:SecureTransport\":\"true\"}}}}");

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
    }

    @Test
    void aDenyOfRequestsNotSentOverTlsDoesNotRefuseAServicesCallAsTheRole() {
        role(TRUST, ALLOW, "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"s3:PutObject\","
                + "\"Resource\":\"*\",\"Condition\":{\"BoolIfExists\":{\"aws:SecureTransport\":\"false\"}}}}");

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
    }

    @Test
    void aDenyInTheTargetsOwnPolicyRefusesTheCall() {
        role(TRUST, ALLOW);
        String denyInBucket = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                "Action":"s3:PutObject","Resource":"*"}]}""";
        ServiceRoleAuthorizer withPolicies = withBucket(null, denyInBucket);

        assertTrue(withPolicies.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());
        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
    }

    /** The authorizer with the account's bucket in {@code region} whose policy is {@code policy}, null for none. */
    private ServiceRoleAuthorizer withBucket(String region, String policy) {
        return ServiceRoleAuthorizers.over(config, iamService,
                ServiceRoleAuthorizers.buckets(ACCOUNT_ID, region, policy));
    }

    private static String inRegion(String effect, String principal, String region) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect + "\"," + principal
                + "\"Action\":[\"s3:PutObject\",\"kinesis:ListStreams\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"" + region + "\"}}}]}";
    }

    private static boolean allows(ServiceRoleAuthorizer authorizer, String sourceArn, Permission permission) {
        return authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, sourceArn, List.of(permission)).isEmpty();
    }

    @Test
    void aDenyOnTheRegionOfTheCallRefusesTheRoleOnABucket() {
        role(TRUST, ALLOW, inRegion("Deny", "", "us-east-1"));

        assertFalse(allows(authorizer, SOURCE_ARN, PERMISSION));
        assertTrue(allows(authorizer, SOURCE_ARN.replace("us-east-1", "eu-west-1"), PERMISSION));
        assertFalse(allows(withBucket("us-east-1", null), SOURCE_ARN.replace("us-east-1", "eu-west-1"), PERMISSION));
        assertTrue(allows(withBucket("eu-west-1", null), SOURCE_ARN, PERMISSION),
                "the Region of the bucket is the one called");
    }

    @Test
    void anAllowOnTheRegionOfTheCallAdmitsTheRoleOnABucketThere() {
        role(TRUST, inRegion("Allow", "", "us-east-1"));

        assertTrue(allows(authorizer, SOURCE_ARN, PERMISSION));
        assertFalse(allows(authorizer, SOURCE_ARN.replace("us-east-1", "eu-west-1"), PERMISSION));
        assertFalse(allows(withBucket("eu-west-1", null), SOURCE_ARN, PERMISSION));
    }

    @Test
    void aBucketPolicyDeniesTheRegionOfTheRolesCall() {
        role(TRUST, ALLOW);
        String denied = inRegion("Deny", "\"Principal\":\"*\",", "us-east-1");

        assertFalse(allows(withBucket(null, denied), SOURCE_ARN, PERMISSION));
        assertFalse(allows(withBucket("us-east-1", denied), SOURCE_ARN, PERMISSION));
        assertTrue(allows(withBucket("eu-west-1", denied), SOURCE_ARN, PERMISSION));
    }

    @Test
    void aCallWhoseRegionIsNotKnownIsRefused() {
        role(TRUST, ALLOW);

        assertFalse(allows(authorizer, null, PERMISSION));
        assertFalse(allows(authorizer, "arn:aws:s3:::source", PERMISSION));
        assertTrue(allows(withBucket("us-east-1", null), null, PERMISSION));
        assertTrue(allows(authorizer, null, new Permission("s3:PutObject", RESOURCE, "us-east-1")));
    }

    @Test
    void aCallOnNoResourceIsDecidedInTheRegionThePermissionNames() {
        role(TRUST, inRegion("Allow", "", "us-west-2"));

        assertTrue(allows(authorizer, null, new Permission("kinesis:ListStreams", "*", "us-west-2")));
        assertTrue(allows(authorizer, SOURCE_ARN, new Permission("kinesis:ListStreams", "*", "us-west-2")));
        assertFalse(allows(authorizer, SOURCE_ARN, new Permission("kinesis:ListStreams", "*")));
        assertFalse(allows(authorizer, null, new Permission("kinesis:ListStreams", "*")));
    }

    private static String ofAccount(String effect, String key, String account) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect + "\","
                + "\"Action\":[\"s3:PutObject\",\"kinesis:ListStreams\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"" + key + "\":\"" + account + "\"}}}]}";
    }

    /** The authorizer with a bucket of another account, whose policy allows the role. */
    private ServiceRoleAuthorizer withAnotherAccountsBucket() {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                "Action":"s3:PutObject","Resource":"*"}]}""".formatted(ROLE_ARN);
        return ServiceRoleAuthorizers.over(config, iamService,
                ServiceRoleAuthorizers.buckets(OTHER_ACCOUNT_ID, null, policy));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:ResourceAccount", "s3:ResourceAccount"})
    void aDenyOnTheBucketsAccountRefusesTheRole(String key) {
        role(TRUST, ALLOW, ofAccount("Deny", key, OTHER_ACCOUNT_ID));
        assertFalse(allows(withAnotherAccountsBucket(), SOURCE_ARN, PERMISSION));
        assertTrue(allows(authorizer, SOURCE_ARN, PERMISSION));

        role(TRUST, ALLOW, ofAccount("Deny", key, ACCOUNT_ID));
        assertTrue(allows(withAnotherAccountsBucket(), SOURCE_ARN, PERMISSION));
        assertFalse(allows(authorizer, SOURCE_ARN, PERMISSION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:ResourceAccount", "s3:ResourceAccount"})
    void anAllowOnTheBucketsAccountAdmitsTheRoleToThatAccountsBucket(String key) {
        role(TRUST, ofAccount("Allow", key, ACCOUNT_ID));
        assertTrue(allows(authorizer, SOURCE_ARN, PERMISSION));
        assertFalse(allows(withAnotherAccountsBucket(), SOURCE_ARN, PERMISSION));
    }

    @Test
    void aResourceWhoseOwnerIsNotKnownIsRefused() {
        role(TRUST, ALLOW);

        assertFalse(allows(ServiceRoleAuthorizers.over(config, iamService), SOURCE_ARN, PERMISSION));
        assertFalse(allows(ServiceRoleAuthorizers.over(config, iamService,
                ServiceRoleAuthorizers.buckets(null, "us-east-1", null)), SOURCE_ARN, PERMISSION));
        assertFalse(allows(authorizer, SOURCE_ARN, new Permission("s3:PutObject", "my-bucket")));
    }

    @Test
    void aCallOnNoResourceIsOfTheRolesAccount() {
        Permission list = new Permission("kinesis:ListStreams", "*");

        role(TRUST, ofAccount("Allow", "aws:ResourceAccount", ACCOUNT_ID));
        assertTrue(allows(authorizer, SOURCE_ARN, list));
        role(TRUST, ofAccount("Allow", "aws:ResourceAccount", OTHER_ACCOUNT_ID));
        assertFalse(allows(authorizer, SOURCE_ARN, list));
    }

    @Test
    void aDenyOnTheServiceRolesOwnTagsRefusesTheCall() {
        IamRole tagged = role(TRUST, ALLOW, "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"s3:PutObject\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:PrincipalTag/team\":\"blue\"}}}}");
        tagged.setTags(Map.of("team", "blue"));

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());
        tagged.setTags(Map.of("team", "red"));
        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
    }

    @Test
    void aDenyOnTheServiceRolesTypeOrOrganizationRefusesTheCall() {
        role(TRUST, ALLOW, "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"s3:PutObject\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:PrincipalType\":\"AssumedRole\"}}}}");
        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());

        role(TRUST, ALLOW, "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"s3:PutObject\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:PrincipalOrgID\":\"o-example\"}}}}");
        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
        when(iamService.organizationContextOf(ACCOUNT_ID)).thenReturn(Optional.of(
                new PrincipalOrganization.OrganizationContext("o-example", Map.of(), "/")));
        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());
    }

    @Test
    void enforcementOffAllowsEverything() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertTrue(authorizer.refusal("not-an-arn", ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
        verifyNoInteractions(iamService);
    }

    @Test
    void missingRoleIsRefused() {
        when(iamService.findRole(ACCOUNT_ID, "service-role")).thenReturn(Optional.empty());

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).orElseThrow().contains("does not exist"));
    }

    @Test
    void roleOfAnotherAccountIsRefusedWithoutLookup() {
        Optional<String> refusal = authorizer.refusal("arn:aws:iam::999999999999:role/service-role",
                ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN, List.of(PERMISSION));

        assertTrue(refusal.orElseThrow().contains("belongs to another account"));
        verify(iamService, never()).findRole(anyString(), anyString());
    }

    @Test
    void nonRoleArnIsRefused() {
        assertTrue(authorizer.refusal("arn:aws:iam::" + ACCOUNT_ID + ":user/someone",
                ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN, List.of(PERMISSION)).orElseThrow()
                .contains("is not an IAM role"));
        assertTrue(authorizer.refusal("invalid-arn",
                ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN, List.of(PERMISSION)).orElseThrow()
                .contains("is not a valid ARN"));
    }

    @Test
    void untrustedServicePrincipalIsRefused() {
        role(TRUST.replace("events.amazonaws.com", "lambda.amazonaws.com"), ALLOW);

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).orElseThrow().contains("does not trust events.amazonaws.com"));
    }

    @Test
    void missingPermissionIsRefusedAndNamesActionAndResource() {
        role(TRUST, ALLOW);
        Permission other = new Permission("s3:GetObject", RESOURCE);

        assertEquals("The role " + ROLE_ARN + " is not authorized to perform s3:GetObject on " + RESOURCE + ".",
                authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                        List.of(other)).orElseThrow());
    }

    @Test
    void everyPermissionMustBeAllowed() {
        role(TRUST, ALLOW);
        Permission denied = new Permission("s3:DeleteObject", RESOURCE);

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION, denied)).orElseThrow().contains("s3:DeleteObject"));
    }

    @Test
    void scpDenyIsRefused() {
        role(TRUST, ALLOW);
        when(scps.effectiveScpLevels(ACCOUNT_ID)).thenReturn(List.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny",
                "Action":"s3:PutObject","Resource":"*"}]}""")));

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());
    }

    @Test
    void permissionsBoundaryDenyIsRefused() {
        role(TRUST, ALLOW);
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(new CallerContext(
                List.of(ALLOW), null, """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Action":"sqs:*","Resource":"*"}]}"""));

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());
    }

    @Test
    void sourceArnTrustConditionIsEvaluated() {
        String conditionalTrust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}""".formatted(SOURCE_ARN);
        role(conditionalTrust, ALLOW);

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());
        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, "arn:aws:events:us-east-1:123456789012:rule/other",
                List.of(PERMISSION)).isPresent());
    }

    /** The role's own tags are in its trust policy's context, as for every assume of the role. */
    @Test
    void roleTagTrustConditionIsEvaluated() {
        String conditionalTrust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"%s"}}}]}""";
        role(conditionalTrust.formatted("data"), ALLOW).setTags(Map.of("team", "data"));

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());

        role(conditionalTrust.formatted("other"), ALLOW).setTags(Map.of("team", "data"));

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());
    }

    @Test
    void sourceAccountTrustConditionIsEvaluated() {
        String conditionalTrust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"aws:SourceAccount":"%s"}}}]}""".formatted(ACCOUNT_ID);
        role(conditionalTrust, ALLOW);

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isEmpty());

        String mismatchTrust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"events.amazonaws.com"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"aws:SourceAccount":"999999999999"}}}]}""";
        role(mismatchTrust, ALLOW);

        assertTrue(authorizer.refusal(ROLE_ARN, ACCOUNT_ID, SERVICE_PRINCIPAL, SOURCE_ARN,
                List.of(PERMISSION)).isPresent());
    }
}
