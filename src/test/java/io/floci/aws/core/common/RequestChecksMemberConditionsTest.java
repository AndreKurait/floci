package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.codebuild.CodeBuildRequestConditionSpelling;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.route53.Route53Service;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RequestChecksMemberConditionsTest {

    @Test
    void jsonMetricNamespaceReachesThePrimaryPermission() throws Exception {
        assertContext("cloudwatch:PutMetricData", "{\"Namespace\":\"Allowed\"}",
                "cloudwatch:namespace", List.of("Allowed"));
    }

    @Test
    void queryMetricNamespaceUsesTheSameFirstValueAsTheHandler() {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.add("Namespace", "Allowed");
        request.add("Namespace", "Other");
        List<RequestChecks.Check> checks = RequestChecks.ofForm("cloudwatch:PutMetricData", request,
                "aws", "us-east-1", "000000000000", null, new PassedRoleLookups(null, List.of()), null);

        assertFalse(checks.isEmpty());
        checks.forEach(check -> assertEquals(List.of("Allowed"), check.context().get("cloudwatch:namespace")));
        assertEquals(List.of("Allowed", "Other"), request.get("Namespace"));
    }

    @Test
    void jsonBooleanStringsUseTheHandlersTypedCoercion() throws Exception {
        assertContext("eks:CreateCluster", """
                {"name":"demo","resourcesVpcConfig":{"endpointPrivateAccess":"yes",
                "endpointPublicAccess":false}}""", "eks:endpointPrivateAccess", List.of("true"));
        assertContext("eks:CreateCluster", """
                {"name":"demo","resourcesVpcConfig":{"endpointPublicAccess":false}}""",
                "eks:endpointPublicAccess", List.of("false"));
    }

    @Test
    void numericBooleanMembersGiveNoConditionValue() throws Exception {
        List<RequestChecks.Check> checks = checks("eks:CreateCluster", """
                {"name":"demo","resourcesVpcConfig":{"endpointPrivateAccess":1}}""");

        assertFalse(checks.isEmpty());
        checks.forEach(check -> assertFalse(check.context().containsKey("eks:endpointPrivateAccess")));
    }

    /** What a request sent on a caller's behalf makes takes its own tags from it, as a direct request's does. */
    @Test
    void whatARequestMakesHasTheTagsItIsGivenAsItsOwn() throws Exception {
        List<RequestChecks.Check> checks = checks("aws-marketplace:StartChangeSet", """
                {"Catalog":"AWSMarketplace","ChangeSetTags":[{"Key":"team","Value":"set"}],"ChangeSet":[
                 {"ChangeType":"CreateProduct","Entity":{"Type":"SaaSProduct@1.0"},
                  "EntityTags":[{"Key":"team","Value":"new"}]},
                 {"ChangeType":"UpdateInformation","Entity":{"Type":"AmiProduct@1.0","Identifier":"prod-1"}}]}""");
        Function<String, Set<String>> own = name -> checks.stream()
                .filter(check -> check.resource().endsWith("AWSMarketplace/" + name))
                .map(check -> check.action() + " " + check.context().get("aws:ResourceTag/team"))
                .collect(Collectors.toSet());

        assertEquals(Set.of("aws-marketplace:StartChangeSet [set]", "aws-marketplace:TagResource [set]"),
                own.apply("ChangeSet/*"));
        assertEquals(Set.of("aws-marketplace:StartChangeSet [new]", "aws-marketplace:TagResource [new]"),
                own.apply("SaaSProduct/*"));
        assertEquals(Set.of("aws-marketplace:StartChangeSet null"), own.apply("AmiProduct/prod-1"));
    }

    @Test
    void nullMembersGiveNoConditionValue() throws Exception {
        List<RequestChecks.Check> checks = checks("cloudwatch:PutMetricData", "{\"Namespace\":null}");

        assertFalse(checks.isEmpty());
        checks.forEach(check -> assertFalse(check.context().containsKey("cloudwatch:namespace")));
    }

    @Test
    void compoundMembersKeepTheGeneratedFormat() throws Exception {
        assertContext("route53:AssociateVPCWithHostedZone", """
                {"HostedZoneId":"Z123","VPC":{"VPCId":"vpc-123","VPCRegion":"us-east-1"}}""",
                "route53:VPCs", List.of("VPCId=vpc-123,VPCRegion=us-east-1"));
    }

    @Test
    void aLaterNamedListMemberSuppliesTheExecutedValue() throws Exception {
        assertContext("codebuild:CreateProject", """
                {"name":"project","environment":{"environmentVariables":[
                {"name":"TEAM","value":"old"},{"name":"TEAM","value":"new"}]}}""",
                "codebuild:environment.environmentVariables/TEAM.value", List.of("new"));
    }

    @Test
    void aLoadBalancersSubnetsAreReadFromEitherListOfAnSdkInput() throws Exception {
        for (String operation : List.of("CreateLoadBalancer", "SetSubnets")) {
            assertContext("elasticloadbalancing:" + operation, """
                    {"SubnetMappings":[{"SubnetId":"subnet-a"},{"SubnetId":"subnet-b"}]}""",
                    "elasticloadbalancing:Subnet", List.of("subnet-a", "subnet-b"));
            assertContext("elasticloadbalancing:" + operation, "{\"Subnets\":[\"subnet-a\",\"subnet-b\"]}",
                    "elasticloadbalancing:Subnet", List.of("subnet-a", "subnet-b"));
        }
    }

    @Test
    void anAliasedOperationReadsItsOwnRequestMembers() throws Exception {
        assertContext("bedrock:Converse", """
                {"modelId":"model","guardrailConfig":{
                "guardrailIdentifier":"arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1",
                "guardrailVersion":"2"}}""", "bedrock:GuardrailIdentifier",
                List.of("arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1:2"));
    }

    @Test
    void aDraftGuardrailOmitsTheGeneratedVersionSuffix() throws Exception {
        assertContext("bedrock:Converse", """
                {"modelId":"model","guardrailConfig":{
                "guardrailIdentifier":"arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1",
                "guardrailVersion":"DRAFT"}}""", "bedrock:GuardrailIdentifier",
                List.of("arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1"));
    }

    @Test
    void xmlElementListsAreReadFromTheirSdkInputArrays() throws Exception {
        assertContext("route53:ChangeResourceRecordSets", """
                {"HostedZoneId":"Z123","ChangeBatch":{"Changes":[{"Action":"UPSERT",
                "ResourceRecordSet":{"Name":"MiXeD.Example.test.","Type":"A"}}]}}""",
                "route53:ChangeResourceRecordSetsNormalizedRecordNames", List.of("MiXeD.Example.test."));
    }

    @Test
    void queryLocationsAreReadFromTheirSdkInputMembers() throws Exception {
        assertContext("route53:ListHostedZonesByVPC", "{\"VPCId\":\"vpc-123\",\"VPCRegion\":\"us-east-1\"}",
                "route53:VPCs", List.of("VPCId=vpc-123,VPCRegion=us-east-1"));
    }

    @Test
    void headerLocationsAreReadFromTheirSdkInputMembers() throws Exception {
        assertContext("bedrock:InvokeModel", """
                {"modelId":"model","guardrailIdentifier":
                "arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1","guardrailVersion":"2"}""",
                "bedrock:GuardrailIdentifier", List.of("arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1:2"));
    }

    @Test
    void pathLocationsAreReadFromTheirSdkInputMembers() throws Exception {
        String policy = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy";
        assertContext("eks:DisassociateAccessPolicy", "{\"clusterName\":\"demo\",\"policyArn\":\"" + policy + "\"}",
                "eks:policyArn", List.of(policy));
    }

    /** A guardrail an SDK input names by its ID is the one of that ID in the request's account and Region. */
    @Test
    void aGuardrailNamedByItsIdSuppliesItsArn() throws Exception {
        assertContext("bedrock:InvokeModel", """
                {"modelId":"model","guardrailIdentifier":"gr1","guardrailVersion":"2"}""",
                "bedrock:GuardrailIdentifier", List.of("arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1:2"));
    }

    /** A thing is named by its name alone, which may hold colons, so one that starts as an ARN does is a name too. */
    @Test
    void aThingsNameSuppliesItsArn() throws Exception {
        for (String thing : List.of("lamp", "arn:aws:iot:us-east-1:000000000000:lamp")) {
            assertContext("iot:AttachThingPrincipal", """
                    {"thingName":"%s","principal":"arn:aws:iot:us-east-1:000000000000:cert/abc"}""".formatted(thing),
                    "iot:thingArn", List.of("arn:aws:iot:us-east-1:000000000000:thing/" + thing));
        }
    }

    /** A key holding the ARN of a type of resource holds the one its request gives by its name alone. */
    @Test
    void aModelsNameSuppliesItsArn() throws Exception {
        assertContext("sagemaker:CreateTransformJob", """
                {"TransformJobName":"score","ModelName":"churn"}""",
                "sagemaker:ModelArn", List.of("arn:aws:sagemaker:us-east-1:000000000000:model/churn"));
        assertContext("ses:CreateAddonInstance", """
                {"AddonSubscriptionId":"as-1"}""", "ses:AddonSubscriptionArn",
                List.of("arn:aws:ses:us-east-1:000000000000:addon-subscription/as-1"));
    }

    /** Cloud Map's instance requests give their service by its ID or its ARN, the one they are checked on. */
    @Test
    void aCloudMapServiceSuppliesItsArnByItsIdOrItsArn() throws Exception {
        String arn = "arn:aws:servicediscovery:us-east-1:000000000000:service/srv-1";
        for (String service : List.of("srv-1", arn)) {
            assertContext("servicediscovery:RegisterInstance", """
                    {"ServiceId":"%s","InstanceId":"one","Attributes":{"AWS_INSTANCE_IPV4":"10.0.0.1"}}"""
                    .formatted(service), "servicediscovery:ServiceArn", List.of(arn));
        }
    }

    /**
     * A CreateService's namespace is its {@code NamespaceId}, and the one of its {@code DnsConfig} only where the
     * request has no other, so the key never holds a namespace the service is not made in.
     */
    @Test
    void aCloudMapServicesNamespaceSuppliesItsArnAsCloudMapReadsIt() throws Exception {
        String arn = "arn:aws:servicediscovery:us-east-1:000000000000:namespace/ns-1";
        for (String namespace : List.of(
                "\"NamespaceId\":\"ns-1\"",
                "\"NamespaceId\":\"" + arn + "\"",
                "\"DnsConfig\":{\"NamespaceId\":\"ns-1\"}",
                "\"NamespaceId\":null,\"DnsConfig\":{\"NamespaceId\":\"ns-1\"}",
                "\"NamespaceId\":\"ns-1\",\"DnsConfig\":{\"NamespaceId\":\"ns-2\"}")) {
            assertContext("servicediscovery:CreateService", "{\"Name\":\"orders\"," + namespace + "}",
                    "servicediscovery:NamespaceArn", List.of(arn));
        }
        assertContext("servicediscovery:CreateService", "{\"Name\":\"orders\"}", "servicediscovery:NamespaceArn",
                null);
    }

    @Test
    void selectedTableNameMembersSupplyTheirConditionValues() throws Exception {
        assertContext("s3tables:GetTable", """
                {"tableBucketARN":"arn:aws:s3tables:us-east-1:000000000000:bucket/bucket",
                "namespace":"analytics","name":"events"}""", "s3tables:namespace", List.of("analytics"));
    }

    @Test
    void namesIgnoredInFavorOfAnExplicitTableArnGiveNoConditionValue() throws Exception {
        List<RequestChecks.Check> checks = checks("s3tables:GetTable", """
                {"tableArn":"arn:aws:s3tables:us-east-1:000000000000:bucket/bucket/table/table-id",
                "tableBucketARN":"arn:aws:s3tables:us-east-1:000000000000:bucket/other",
                "namespace":"ignored","name":"ignored"}""");

        assertFalse(checks.isEmpty());
        checks.forEach(check -> {
            assertFalse(check.context().containsKey("s3tables:namespace"));
            assertFalse(check.context().containsKey("s3tables:tableName"));
        });
    }

    @Test
    void membersInsideJsonDocumentsRetainTheirPaths() throws Exception {
        String pattern = JacksonConfig.jsonMapper().writeValueAsString(Map.of("source", List.of("aws.ec2")));
        String request = JacksonConfig.jsonMapper().writeValueAsString(Map.of("Name", "rule", "EventPattern", pattern));
        assertContext("events:PutRule", request, "events:source", List.of("aws.ec2"));
    }

    @Test
    void mapEntriesFillTheirConditionKeyIncludingABlankValue() throws Exception {
        assertContext("kms:Encrypt", """
                {"KeyId":"key","EncryptionContext":{"AppName":""}}""",
                "kms:EncryptionContext:AppName", List.of(""));
    }

    @Test
    void authorizationUsesTheNamespacesRegisteredSpelling() throws Exception {
        JsonNode body = JacksonConfig.jsonMapper().readTree("""
                {"HostedZoneId":"Z123","ChangeBatch":{"Changes":[{"Action":"UPSERT",
                "ResourceRecordSet":{"Name":"MiXeD.Example.test.","Type":"A"}}]}}""");
        assertAuthorizedContext("route53:ChangeResourceRecordSets", body,
                mock(Route53Service.class, CALLS_REAL_METHODS),
                "route53:ChangeResourceRecordSetsNormalizedRecordNames", List.of("mixed.example.test"));
    }

    @Test
    void authorizationUsesServiceDefaultsWithoutChangingTheRequest() throws Exception {
        JsonNode body = JacksonConfig.jsonMapper().readTree("""
                {"name":"project","environment":{"environmentVariables":[{"name":"TEAM","value":null}]}}""");
        JsonNode before = body.deepCopy();
        assertAuthorizedContext("codebuild:CreateProject", body, new CodeBuildRequestConditionSpelling(),
                "codebuild:environment.environmentVariables/TEAM.value", List.of(""));
        assertEquals(before, body);
    }

    // The keys read for the request when a check is decided leave an ignored name out too, so the decided check has
    // what the direct request's has: no value for the namespace a GetTable names beside the table's ARN.
    @Test
    void namesIgnoredInFavorOfAnExplicitTableArnGiveTheDecidedCheckNoValue() throws Exception {
        JsonNode body = JacksonConfig.jsonMapper().readTree("""
                {"tableArn":"arn:aws:s3tables:us-east-1:000000000000:bucket/bucket/table/table-id",
                "tableBucketARN":"arn:aws:s3tables:us-east-1:000000000000:bucket/other",
                "namespace":"ignored","name":"ignored"}""");
        assertAuthorizedContext("s3tables:GetTable", body, new CodeBuildRequestConditionSpelling(),
                "s3tables:namespace", null);
        assertAuthorizedContext("s3tables:GetTable", body, new CodeBuildRequestConditionSpelling(),
                "s3tables:tableName", null);
    }

    private static void assertAuthorizedContext(String operation, JsonNode body, RequestConditionSpelling spelling,
                                                 String key, List<String> expected) {
        Instance<RequestConditionSpelling> spellings = absent();
        when(spellings.isUnsatisfied()).thenReturn(false);
        when(spellings.iterator()).thenAnswer(ignored -> List.of(spelling).iterator());
        RequestContext request = new RequestContext();
        request.setAccountId("000000000000");
        request.setRegion("us-east-1");
        request.setPartition("aws");
        IamConditionContextResolver conditions = new IamConditionContextResolver(absent(), absent(), absent(), absent(),
                absent(), spellings, absent(), absent(), request, new RegionResolver("us-east-1", "000000000000"),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null, mock(ResolvedServiceCatalog.class));
        RoleResourceAccessAuthorizer authorizer = new RoleResourceAccessAuthorizer(mock(IamService.class),
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), absent(), new ResourceArnBuilder(), conditions,
                new PassedRoleLookups(null, List.of()));
        AtomicInteger observed = new AtomicInteger();
        String action = action(operation);
        Optional<String> refusal = authorizer.requestRefusalAs(operation, SentRequest.json(body), "aws", "us-east-1",
                "000000000000",
                (check, context) -> {
                    if (action.equals(check.action())) {
                        observed.incrementAndGet();
                        assertEquals(expected, context.get(key));
                    }
                    return Optional.empty();
                }, held -> Optional.empty());
        assertEquals(Optional.empty(), refusal);
        assertTrue(observed.get() > 0);
    }

    private static <T> Instance<T> absent() {
        Instance<T> instance = mock(Instance.class);
        when(instance.isUnsatisfied()).thenReturn(true);
        when(instance.iterator()).thenAnswer(ignored -> List.<T>of().iterator());
        return instance;
    }

    private static String action(String operation) {
        int colon = operation.indexOf(':');
        return IamAuthorizedActions.actionFor(operation.substring(0, colon), operation.substring(colon + 1));
    }

    private static void assertContext(String operation, String request, String key, List<String> expected)
            throws Exception {
        List<RequestChecks.Check> checks = checks(operation, request);
        String action = action(operation);
        List<RequestChecks.Check> primary = checks.stream().filter(check -> action.equals(check.action())).toList();
        assertFalse(primary.isEmpty());
        primary.forEach(check -> assertEquals(expected, check.context().get(key)));
    }

    private static List<RequestChecks.Check> checks(String operation, String request) throws Exception {
        JsonNode body = JacksonConfig.jsonMapper().readTree(request);
        return RequestChecks.of(operation, body, "aws", "us-east-1", "000000000000", null,
        new PassedRoleLookups(null, List.of()));
    }
}
