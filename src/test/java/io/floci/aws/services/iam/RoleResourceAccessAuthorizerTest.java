package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.testing.TableKeyFixtures;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoleResourceAccessAuthorizerTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/exec";
    private static final String ROLE_ID = "AROAEXAMPLEEXEC";
    private static final String ACTION = "lambda:InvokeFunction";
    private static final String OWN_FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:sum";
    private static final String OTHER_FUNCTION = "arn:aws:lambda:eu-west-1:" + OTHER_ACCOUNT + ":function:sum";
    private static final String SNAPSHOT = "arn:aws:redshift:us-east-1:" + OTHER_ACCOUNT + ":snapshot:prod/nightly";
    private static final String SUBSCRIPTION = "arn:aws:sns:us-east-1:" + OTHER_ACCOUNT
            + ":shared:2f1c8d9e-5b1a-4c0f-9a3d-7e6b5a4c3d2e";
    private static final String INVOKE_ANYTHING = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"}]}""";
    private static final String INVOKE_INCOMPLETE_ARN = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction",
            "Resource":"arn:aws:lambda"}]}""";
    private static final String INVOKE_ONLY_OVER_TLS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
               "Condition":{"Bool":{"aws:SecureTransport":"true"}}}]}""";
    private static final String DENY_PLAIN_TRANSPORT = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"*",
               "Condition":{"BoolIfExists":{"aws:SecureTransport":"false"}}}]}""";

    private static final String TABLE = TableKeyFixtures.TABLE;
    private static final String TABLE_KEY = TableKeyFixtures.KEY;
    private static final IamAuthorizedActions.HeldUse READ_HELD_USE = TableKeyFixtures.READ_HELD_USE;
    private static final IamAuthorizedActions.Forwarded DECRYPT_THROUGH_S3 = new IamAuthorizedActions.Forwarded(
            "kms:Decrypt", "key", "kms:ViaService", "s3", false, null, null, null);

    private ResourcePolicyProvider functionPolicies;
    private IamService iamService;
    private IamConditionContextResolver conditionContext;
    private RoleResourceAccessAuthorizer authorizer;
    private IamRole role;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        iamService = mock(IamService.class);
        functionPolicies = mock(ResourcePolicyProvider.class);
        when(functionPolicies.getResourcePolicies(anyString(), anyString(), anyString())).thenReturn(List.of());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        role = new IamRole();
        role.setArn(ROLE);
        role.setRoleId(ROLE_ID);
        when(iamService.findRole(ACCOUNT, "exec")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING)));
        conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        when(conditionContext.withEc2EntryContext(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(call -> call.getArgument(4));
        when(conditionContext.withMadeResources(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyMap(), any())).thenAnswer(call -> call.getArgument(6));
        when(conditionContext.withEc2EntryContext(anyString(), anyString(), anyString(), anyString(), anyMap(),
                any())).thenAnswer(call -> call.getArgument(5));
        when(conditionContext.withInheritedKeys(anyString(), anyString(), anyMap(), anyString(), anyString(), any()))
                .thenAnswer(call -> call.getArgument(5));
        when(conditionContext.withTaggingApiResourceContext(any(), anyString(), anyString(), anyString(),
                anyString())).thenAnswer(call -> List.of(call.<Map<String, List<String>>>getArgument(0)));
        authorizer = new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, new ResourceArnBuilder(), conditionContext, new PassedRoleLookups(iamService, List.of()));
    }

    @Test
    void aRoleItsOwnPoliciesAllowInvokesAFunctionOfItsAccountWithoutAResourcePolicy() {
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    /** Of a request known in part, only what is known can refuse it, and one ARN it can mean is the one it means. */
    @Test
    void aNeededActionIsRefusedOnlyByWhatIsKnownOfTheResource() {
        String keys = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"kms:ScheduleKeyDeletion","Resource":"%sone"}]}""".formatted(keys);

        assertThat(needed(policy, "kms:ScheduleKeyDeletion", List.of()), equalTo(Optional.empty()));
        assertThat(needed(policy, "kms:ScheduleKeyDeletion", List.of(keys + "one")), equalTo(Optional.empty()));
        assertThat(needed(policy, "kms:ScheduleKeyDeletion", List.of(keys + "one", keys + "two")),
                equalTo(Optional.empty()));
        assertThat(needed(policy, "kms:ScheduleKeyDeletion", List.of(keys + "two")).orElse(""),
                containsString("on resource: " + keys + "two"));
        assertThat(needed(policy, "kms:DisableKey", List.of()).isPresent(), equalTo(true));
    }

    /** A key read from what the service holds of a resource is absent where it holds nothing for it there. */
    @Test
    void aKeyTheResourceOfANeededActionHasNoValueForIsAbsent() {
        String key = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/one";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"kms:ScheduleKeyDeletion","Resource":"*",
                   "Condition":{"ForAnyValue:StringEquals":{"kms:ResourceAliases":"alias/web"}}}]}""";

        assertThat(needed(policy, "kms:ScheduleKeyDeletion", List.of(key)), equalTo(Optional.empty()));

        when(conditionContext.holds(key)).thenReturn(true);
        assertThat(needed(policy, "kms:ScheduleKeyDeletion", List.of(key)).orElse(""), containsString(key));

        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenReturn(Map.of("kms:ResourceAliases", List.of("alias/web")));
        assertThat(needed(policy, "kms:ScheduleKeyDeletion", List.of(key)), equalTo(Optional.empty()));
    }

    /** A key AWS does not list for an action is on none of its requests, however little is known of them. */
    @Test
    void aKeyAnActionDoesNotListIsAbsentAndOneItListsIsOpen() {
        String allow = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:*","Resource":"*",
                   "Condition":{"StringEquals":{"ec2:InstanceType":"t3.micro"}}}]}""";
        String deny = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:*","Resource":"*",
                   "Condition":{"StringNotEquals":{"ec2:InstanceType":"t3.micro"}}}]}""";
        for (String policy : List.of(allow, deny)) {
            assertThat(needed(policy, "ec2:CreateVpc", List.of()).orElse(""), containsString(":vpc/"));
            assertThat(needed(policy, "ec2:RunInstances", List.of()), equalTo(Optional.empty()));
        }
        String tagged = allow.replace("ec2:InstanceType", "ec2:ResourceTag/team");
        assertThat(needed(tagged, "ec2:TerminateInstances", List.of()), equalTo(Optional.empty()));
        // The Service Reference names this key for the service and lists it for no action.
        String gateways = allow.replace("ec2:InstanceType", "bedrock-agentcore:GatewayAuthorizerType")
                .replace("ec2:*", "bedrock-agentcore:*");
        assertThat(needed(gateways, "bedrock-agentcore:CreateGateway", List.of()), equalTo(Optional.empty()));
    }

    /** A tag that a held resource of another service does not have is absent under the keys of the action's service. */
    @Test
    void aTagTheInstanceOfANeededSsmActionDoesNotHaveIsAbsent() {
        String instances = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/";
        String instance = instances + "i-0123456789abcdef0";
        authorizer = authorizerWith(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ssm";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return List.of(instances + value);
            }
        });
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:CreateAssociation","Resource":"*",
                   "Condition":{"StringEquals":{"ssm:resourceTag/Finance":"WebServer"}}}]}""";
        JsonNode body = JacksonConfig.jsonMapper().readTree("""
                {"Name":"AWS-UpdateSSMAgent","Targets":[{"Key":"InstanceIds","Values":["i-0123456789abcdef0"]}]}""");
        Needed needed = request("ssm:CreateAssociation");

        assertThat(neededRefusal(policy, needed, body), equalTo(Optional.empty()));

        when(conditionContext.holds(instance)).thenReturn(true);
        when(conditionContext.resourceTagPrefixes("ssm:CreateAssociation", instance))
                .thenReturn(List.of("aws:ResourceTag/", "ssm:resourceTag/"));
        assertThat(neededRefusal(policy, needed, body).orElse(""), containsString(instance));
    }

    /** What a request known by its body asks for of an instance EC2 holds is read as a Query request's parameters. */
    @Test
    void aNeededEc2ActionIsCheckedOnTheValuesItsBodyAsksFor() {
        when(conditionContext.holds("arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-0123456789abcdef0"))
                .thenReturn(true);
        when(conditionContext.withEc2EntryContext(anyString(), anyString(), anyString(), anyString(), anyMap(),
                any())).thenAnswer(call -> {
                    Map<String, String> asked = call.getArgument(4);
                    return Map.of("ec2:MetadataHttpTokens", List.of(asked.getOrDefault("HttpTokens", "optional")),
                            "ec2:NewInstanceProfile", List.of(asked.getOrDefault("IamInstanceProfile.Arn", "")));
                });
        String change = "ec2:ModifyInstanceMetadataOptions";
        String deny = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"%s","Resource":"*",
                   "Condition":{"StringEquals":{"ec2:MetadataHttpTokens":"optional"}}}]}""".formatted(change);
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s","Resource":"*",
                   "Condition":{"StringEquals":{"ec2:MetadataHttpTokens":"required",
                                                "ec2:NewInstanceProfile":"web"}}}]}""".formatted(change);
        String body = """
                {"InstanceId":"i-0123456789abcdef0","HttpTokens":"%s","HttpPutResponseHopLimit":2,"HttpEndpoint":null,
                 "IamInstanceProfile":{"Arn":"web"},"Groups":["sg-1"]}""";

        assertThat(neededRefusal(policy, request(change),
                JacksonConfig.jsonMapper().readTree(body.formatted("required"))), equalTo(Optional.empty()));
        assertThat(neededRefusal(policy, request(change),
                JacksonConfig.jsonMapper().readTree(body.formatted("optional"))).orElse(""),
                containsString("instance/i-0123456789abcdef0"));
        // One known to change something of the options may give the tokens too, which the instance has as optional.
        assertThat(neededRefusal(deny, request(change), JacksonConfig.jsonMapper().readTree("""
                {"InstanceId":"i-0123456789abcdef0","HttpPutResponseHopLimit":2}""")), equalTo(Optional.empty()));
        assertThat(neededRefusal(deny, request(change), JacksonConfig.jsonMapper().readTree(
                body.formatted("optional"))).orElse(""), containsString("instance/i-0123456789abcdef0"));
    }

    @Test
    void aNeededActionNoTableReadsIsOpenAndOneWithoutAResourceTypeIsNot() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["nosuch:Make","sqs:ListQueues"],"Resource":"arn:aws:x:::one"}]}""";

        assertThat(needed(policy, "nosuch:Make", List.of()), equalTo(Optional.empty()));
        assertThat(needed(policy, "sqs:ListQueues", List.of()).isPresent(), equalTo(true));
    }

    /**
     * Every server is the resource AWS checks a CreateServer on, not one a part of the request leaves open: a grant on
     * one server does not make another. The tags of the one made are on a server not known yet.
     */
    @Test
    void anActionAwsIsRecordedToRefuseOnEveryResourceIsNeededOnThemAll() {
        String servers = "arn:aws:transfer:us-east-1:" + ACCOUNT + ":server/";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["transfer:CreateServer","transfer:TagResource"],"Resource":"%s"}]}""";
        String create = "transfer:CreateServer";

        assertThat(needed(policy.formatted(servers + "s-one"), create, List.of()).orElse(""),
                containsString("on resource: " + servers + "*"));
        assertThat(needed(policy.formatted(servers + "s-one"), create, List.of(servers + "s-one")).orElse(""),
                containsString("on resource: " + servers + "*"));
        assertThat(needed(policy.formatted(servers + "*"), create, List.of()), equalTo(Optional.empty()));
        assertThat(needed(policy.formatted("*"), create, List.of()), equalTo(Optional.empty()));
        assertThat(tagged(policy.formatted(servers + "s-one"), create, "transfer:TagResource", "any"),
                equalTo(Optional.empty()));
    }

    @Test
    void aCallAuthorizedAsItsMethodIsNeededOnTheResourceItsRequestNames() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["apigateway:POST","apigateway:PATCH"],
                   "Resource":["arn:aws:apigateway:us-east-1::/restapis",
                               "arn:aws:apigateway:us-east-1::/restapis/one"]}]}""";

        assertThat(method(policy, "PATCH", "UpdateRestApi", "restApiId", "one"), equalTo(Optional.empty()));
        assertThat(method(policy, "PATCH", "UpdateRestApi", "restApiId", "two").orElse(""),
                containsString("::/restapis/two"));
        assertThat(method(policy, "PATCH", "UpdateRestApi", "Unknown", "two"), equalTo(Optional.empty()));
        assertThat(method(policy, "DELETE", "DeleteRestApi", "restApiId", "one").isPresent(), equalTo(true));
        assertThat(method(policy, "POST", "CreateRestApi", "name", "one"), equalTo(Optional.empty()));
        assertThat(method(policy, "POST", "CreateApi", "Name", "one").orElse(""), containsString("::/apis"));
    }

    private Optional<String> method(String policy, String method, String operation, String member, String value) {
        return neededRefusal(policy, new Needed("apigateway:" + method, "apigateway:" + operation, null, null,
                List.of(), Map.of(), List.of()), JacksonConfig.jsonMapper().createObjectNode().put(member, value));
    }

    @Test
    void theTaggingOfWhatACreateMakesIsNeededOnTheOneResourceItMakes() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["sqs:TagQueue","ec2:CreateTags"],
                   "Resource":["arn:aws:sqs:us-east-1:%1$s:orders","arn:aws:ec2:us-east-1:%1$s:volume/*"]}]}"""
                .formatted(ACCOUNT);

        assertThat(tagged(policy, "sqs:CreateQueue", "sqs:TagQueue", "orders"), equalTo(Optional.empty()));
        assertThat(tagged(policy, "sqs:CreateQueue", "sqs:TagQueue", "invoices").orElseThrow(),
                containsString("on resource: arn:aws:sqs:us-east-1:" + ACCOUNT + ":invoices"));
        assertThat(tagged(policy, "ec2:CreateVolume", "ec2:CreateTags", "any"), equalTo(Optional.empty()));
        assertThat(tagged(policy, "sns:CreateTopic", "sns:TagResource", "any").isPresent(), equalTo(true));
    }

    /** What a create is checked on beside what it makes, as a security group's VPC is, says nothing of its tags. */
    @Test
    void theTaggingOfWhatACreateMakesIsNeededOnThatWhateverElseTheCreateIsCheckedOn() {
        String groups = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":security-group/";
        JsonNode group = JacksonConfig.jsonMapper().createObjectNode().put("VpcId", "vpc-1");
        Function<String, Optional<String>> tagged = resource -> tagged("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"%s"}]}""".formatted(resource),
                "ec2:CreateSecurityGroup", "ec2:CreateTags", group);

        assertThat(tagged.apply(groups.replace("security-group", "instance") + "*").orElse(""),
                containsString("on resource: " + groups + "*"));
        assertThat(tagged.apply(groups.replace("security-group", "vpc") + "vpc-1").isPresent(), equalTo(true));
        assertThat(tagged.apply(groups + "*"), equalTo(Optional.empty()));
        // The ID it gets is not known, so it may be this one.
        assertThat(tagged.apply(groups + "sg-1"), equalTo(Optional.empty()));
    }

    /** A listener's create is checked on its load balancer alone, whose tags the listener's are not. */
    @Test
    void theTaggingOfWhatACreatePutsUnderAnotherIsNeededOnWhatItMakes() {
        String balancer = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT
                + ":loadbalancer/app/web/50dc6c495c0c9188";
        String listeners = balancer.replace(":loadbalancer/", ":listener/") + "/*";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"elasticloadbalancing:AddTags","Resource":"%s"}]}""";
        JsonNode listener = JacksonConfig.jsonMapper().createObjectNode().put("LoadBalancerArn", balancer);

        assertThat(tagged(policy.formatted(listeners), "elasticloadbalancing:CreateListener",
                "elasticloadbalancing:AddTags", listener), equalTo(Optional.empty()));
        assertThat(tagged(policy.formatted(balancer), "elasticloadbalancing:CreateListener",
                "elasticloadbalancing:AddTags", listener).orElse(""), containsString("on resource: " + listeners));
        // A balancer that is not known yet may be of any kind, and its listeners with it.
        assertThat(tagged(policy.formatted(listeners.replace("/app/", "/net/")), "elasticloadbalancing:CreateListener",
                "elasticloadbalancing:AddTags", JacksonConfig.jsonMapper().createObjectNode()
                        .put("LoadBalancerArn", "*")), equalTo(Optional.empty()));
    }

    /** AWS checks the tags of a new table on its bucket, as CreateTable itself is. */
    @Test
    void theTaggingOfATableIsNeededOnItsBucket() {
        String bucket = "arn:aws:s3tables:us-east-1:" + ACCOUNT + ":bucket/sales";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3tables:TagResource","Resource":"%s"}]}""";
        JsonNode table = JacksonConfig.jsonMapper().createObjectNode().put("tableBucketARN", bucket);

        assertThat(tagged(policy.formatted(bucket), "s3tables:CreateTable", "s3tables:TagResource", table),
                equalTo(Optional.empty()));
        assertThat(tagged(policy.formatted(bucket + "/table/*"), "s3tables:CreateTable", "s3tables:TagResource",
                table).isPresent(), equalTo(true));
    }

    /** The package a version is of is checked for its delete too, and is not what the version's tags are put on. */
    @Test
    void theTaggingOfWhatIsKeptInAnotherIsNeededOnThatAlone() {
        String version = "arn:aws:iot:us-east-1:" + ACCOUNT + ":package/firmware/version/";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"iot:TagResource","Resource":"%sone"}]}""".formatted(version);

        assertThat(taggedVersion(policy, "one"), equalTo(Optional.empty()));
        assertThat(taggedVersion(policy, "two").orElseThrow(), containsString("on resource: " + version + "two"));
    }

    /** Another account can give the capacity of a version only once there is one, so before that it is not asked for. */
    @Test
    void whatIsNotThereYetIsNeededInTheCallersOwnAccountOnly() {
        String concurrency = "lambda:PutProvisionedConcurrencyConfig";
        String nothing = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        Function<String, Optional<String>> ahead = function -> neededRefusal(nothing, new Needed(concurrency,
                concurrency, null, null, List.of(), Map.of(), List.of(), null, true),
                JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", function));

        assertThat(ahead.apply("web").orElse(""), containsString(ACCOUNT + ":function:web:"));
        assertThat(ahead.apply("arn:aws:lambda:us-east-1:" + OTHER_ACCOUNT + ":function:web"),
                equalTo(Optional.empty()));
    }

    /** The connection a database is federated by is passed with the database's create, by an action of its own. */
    @Test
    void aRequestThatPassesAConnectionByItsNameNeedsTheActionOnTheConnection() {
        String create = "{\"Effect\":\"Allow\",\"Action\":\"glue:CreateDatabase\",\"Resource\":\"*\"}";
        String pass = "{\"Effect\":\"Allow\",\"Action\":\"glue:PassConnection\",\"Resource\":\"arn:aws:glue:us-east-1:"
                + ACCOUNT + ":connection/one\"}";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[%s]}";
        JsonNode body = JacksonConfig.jsonMapper().readTree("""
                {"DatabaseInput":{"Name":"d","FederatedDatabase":{"ConnectionName":"one"}}}""");
        Needed needed = request("glue:CreateDatabase");

        assertThat(neededRefusal(policy.formatted(create), needed, body).orElse(""),
                containsString(ACCOUNT + ":connection/one"));
        assertThat(neededRefusal(policy.formatted(create + "," + pass), needed, body), equalTo(Optional.empty()));
        assertThat(neededRefusal(policy.formatted(pass), needed, body).orElse(""), containsString(":catalog"));
    }

    private static Needed request(String operation) {
        return new Needed(operation, operation, null, null, List.of(), Map.of(), List.of());
    }

    private Optional<String> taggedVersion(String policy, String version) {
        return tagged(policy, "iot:DeletePackageVersion", "iot:TagResource", JacksonConfig.jsonMapper()
                .createObjectNode().put("packageName", "firmware").put("versionName", version));
    }

    private Optional<String> tagged(String policy, String create, String tagging, String name) {
        return tagged(policy, create, tagging, JacksonConfig.jsonMapper().createObjectNode().put("QueueName", name));
    }

    private Optional<String> tagged(String policy, String operation, String tagging, JsonNode body) {
        return neededRefusal(policy, new Needed(operation, operation, tagging, null, List.of(), Map.of(), List.of()),
                body);
    }

    private Optional<String> needed(String policy, String action, List<String> held) {
        return neededRefusal(policy, new Needed(action, action.startsWith("nosuch") ? null : action, null,
                null, held, Map.of(), List.of()), JacksonConfig.jsonMapper().createObjectNode());
    }

    private Optional<String> neededRefusal(String policy, Needed needed, JsonNode body) {
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        return authorizer.neededRefusal(needed, SentRequest.json(body), "aws", "us-east-1", ACCOUNT,
                (check, keys) -> evaluator.evaluate(CallerContext.of(List.of(policy)), null, check.action(),
                        check.resource(), keys) == IamPolicyEvaluator.Decision.ALLOW ? Optional.empty()
                        : Optional.of("not authorized on resource: " + check.resource()));
    }

    @Test
    void aGrantOnSecureTransportAdmitsAServicesCallAsTheRole() {
        when(iamService.resolvePrincipalContext(ROLE))
                .thenReturn(CallerContext.of(List.of(INVOKE_ONLY_OVER_TLS)));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aDenyOfRequestsNotSentOverTlsDoesNotRefuseAServicesCallAsTheRole() {
        when(iamService.resolvePrincipalContext(ROLE))
                .thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING, DENY_PLAIN_TRANSPORT)));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aCallTheServiceSentWithoutTlsIsRefusedWhateverTheServiceDefaultsTo() {
        when(iamService.resolvePrincipalContext(ROLE))
                .thenReturn(CallerContext.of(List.of(INVOKE_ONLY_OVER_TLS)));
        Map<String, List<String>> plain = Map.of("aws:SecureTransport", List.of("false"));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", plain).isPresent(), equalTo(true));

        when(iamService.resolvePrincipalContext(ROLE))
                .thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING, DENY_PLAIN_TRANSPORT)));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", plain).isPresent(), equalTo(true));
    }

    @Test
    void aGrantOnSecureTransportAdmitsAServicesCallAsASessionOfTheRole() {
        IamService.CallerArns session = authorizer.serviceSession(role);

        assertThat(authorizer.sessionRefusal(CallerContext.of(List.of(INVOKE_ONLY_OVER_TLS)), session, ACTION,
                OWN_FUNCTION, "us-east-1", Map.of(), null), equalTo(Optional.empty()));
        assertThat(authorizer.sessionRefusal(CallerContext.of(List.of(INVOKE_ANYTHING, DENY_PLAIN_TRANSPORT)),
                session, ACTION, OWN_FUNCTION, "us-east-1", Map.of(), null), equalTo(Optional.empty()));
    }

    @Test
    void aTokenUsedOverPlainHttpIsNotGivenTheTransportOfAServiceCall() {
        String userArn = "arn:aws:iam::" + ACCOUNT + ":user/dev";
        IamService.CallerArns user = new IamService.CallerArns(userArn, userArn, "User", "AIDADEV", "dev", false,
                Map.of());
        TokenCreator creator = new TokenCreator(user, ACCOUNT, null);
        when(iamService.tokenCreatorNow(creator))
                .thenReturn(Optional.of(new IamService.TokenCreatorNow(user,
                        CallerContext.of(List.of(INVOKE_ONLY_OVER_TLS)))));

        assertThat(authorizer.creatorRefusal(creator, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).isPresent(),
                equalTo(true));
        assertThat(authorizer.creatorRefusal(creator, ACTION, OWN_FUNCTION, "us-east-1",
                Map.of("aws:SecureTransport", List.of("false"))).isPresent(), equalTo(true));
        assertThat(authorizer.creatorRefusal(creator, ACTION, OWN_FUNCTION, "us-east-1",
                Map.of("aws:SecureTransport", List.of("true"))), equalTo(Optional.empty()));
    }

    @ParameterizedTest
    @CsvSource({"prod,true", "dev,false"})
    void aConditionalGrantUsesTheInvokingRolesOwnTags(String environment, boolean allowed) {
        iamService.findRole(ACCOUNT, "exec").orElseThrow().setTags(Map.of("Environment", environment));
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                   "Condition":{"StringEquals":{"aws:PrincipalTag/Environment":"prod"}}}]}""")));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.isEmpty(), equalTo(allowed));
    }

    @ParameterizedTest
    @CsvSource({"prod,true", "dev,false"})
    void aConditionalDenyUsesTheInvokingRolesOwnTags(String environment, boolean denied) {
        iamService.findRole(ACCOUNT, "exec").orElseThrow().setTags(Map.of("Environment", environment));
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"*",
                   "Condition":{"StringEquals":{"aws:PrincipalTag/Environment":"prod"}}}]}""")));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.isPresent(), equalTo(denied));
        if (denied) {
            assertThat(refusal.orElseThrow(), containsString("with an explicit deny"));
        }
    }

    @Test
    void requestPrincipalTagsCannotOverrideTheInvokingRolesOwnTags() {
        iamService.findRole(ACCOUNT, "exec").orElseThrow().setTags(Map.of("Environment", "dev"));
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                   "Condition":{"StringEquals":{"aws:PrincipalTag/Environment":"prod"}}}]}""")));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1",
                Map.of("AWS:PRINCIPALTAG/Environment", List.of("prod")));

        assertThat(refusal.isPresent(), equalTo(true));
    }

    @Test
    void aFunctionOfAnotherAccountNeedsItsResourcePolicyToGrantTheRole() {
        when(functionPolicies.getResourcePolicies("lambda", ACTION, OTHER_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(null, OTHER_ACCOUNT)));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OTHER_FUNCTION, "eu-west-1", Map.of());

        assertThat(refusal.orElseThrow(), startsWith("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/exec"));
        assertThat(refusal.orElseThrow(), containsString("no resource-based policy allows the " + ACTION));
    }

    @Test
    void anExplicitDenyInTheResourcePolicyRefusesARoleItsOwnPoliciesAllow() {
        String deny = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":{"AWS":"%s"},
                "Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(ROLE, OWN_FUNCTION);
        when(functionPolicies.getResourcePolicies("lambda", ACTION, OWN_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(deny, ACCOUNT)));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("with an explicit deny in a resource-based policy"));
    }

    /**
     * A subscription of the role's account to a topic of another account has the topic's ARN with an id: as a request
     * sent directly is decided, the role's own policies decide the use of what its account owns there.
     */
    @Test
    void aSubscriptionTheRolesAccountOwnsUnderAnotherAccountsTopicIsDecidedByTheRolesOwnPolicies() {
        allowed("sns:Unsubscribe", "*");

        assertThat(authorizer.refusal(ROLE, "sns:Unsubscribe", SUBSCRIPTION, "us-east-1", Map.of()).orElseThrow(),
                containsString("no resource-based policy allows the sns:Unsubscribe"));
        assertThat(authorizerWhereSubscriptionsBelongTo(ACCOUNT)
                .refusal(ROLE, "sns:Unsubscribe", SUBSCRIPTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aSubscriptionOfAnotherAccountIsNotTheRolesToUse() {
        allowed("sns:Unsubscribe", "*");

        Optional<String> refusal = authorizerWhereSubscriptionsBelongTo(OTHER_ACCOUNT)
                .refusal(ROLE, "sns:Unsubscribe", SUBSCRIPTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("no resource-based policy allows the sns:Unsubscribe"));
    }

    @Test
    void theTopicsPolicyGrantsTheRoleNothingOnASubscriptionItsAccountOwns() {
        allowed("sqs:SendMessage", "*");
        when(functionPolicies.getResourcePolicies("sns", "sns:Unsubscribe", SUBSCRIPTION)).thenReturn(List.of(
                new ResourcePolicy(topicPolicy("Allow"), OTHER_ACCOUNT)));

        Optional<String> refusal = authorizerWhereSubscriptionsBelongTo(ACCOUNT)
                .refusal(ROLE, "sns:Unsubscribe", SUBSCRIPTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("no identity-based policy allows the sns:Unsubscribe"));
    }

    @Test
    void theTopicsPolicyStillRefusesTheRoleOnASubscriptionItsAccountOwns() {
        allowed("sns:Unsubscribe", "*");
        when(functionPolicies.getResourcePolicies("sns", "sns:Unsubscribe", SUBSCRIPTION)).thenReturn(List.of(
                new ResourcePolicy(topicPolicy("Deny"), OTHER_ACCOUNT)));

        Optional<String> refusal = authorizerWhereSubscriptionsBelongTo(ACCOUNT)
                .refusal(ROLE, "sns:Unsubscribe", SUBSCRIPTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("with an explicit deny in a resource-based policy"));
    }

    /**
     * Another account's snapshot, which Redshift shares by its own means and no resource-based policy can: the role's
     * own policies decide, as for a direct request, only where Redshift acts on it in that account.
     */
    @ParameterizedTest
    @CsvSource({"true, true", "false, false"})
    void aResourceItsServiceSharesWithoutAPolicyIsJudgedByTheRolesOwnPolicies(boolean reached, boolean allowed) {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Action":"redshift:RestoreFromClusterSnapshot","Resource":"%s"}]}""".formatted(SNAPSHOT))));
        StoredResourceArns snapshots = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "redshift";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public boolean reachedInItsAccount(String arn, String accountId) {
                return reached && SNAPSHOT.equals(arn);
            }
        };

        Optional<String> refusal = authorizerWith(snapshots)
                .refusal(ROLE, "redshift:RestoreFromClusterSnapshot", SNAPSHOT, "us-east-1", Map.of());

        assertEquals(allowed, refusal.isEmpty(), refusal::toString);
    }

    private static String topicPolicy(String effect) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":{"AWS":"%s"},
                "Action":"sns:Unsubscribe","Resource":"%s"}]}""".formatted(effect, ROLE, SUBSCRIPTION);
    }

    /** An authorizer whose SNS holds each subscription under another account's topic as the {@code owner}'s own. */
    private RoleResourceAccessAuthorizer authorizerWhereSubscriptionsBelongTo(String owner) {
        StoredResourceArns subscriptions = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "sns";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public boolean ownedByCaller(String action, String arn, String accountId) {
                return SUBSCRIPTION.equals(arn) && owner.equals(accountId);
            }
        };
        return authorizerWith(subscriptions);
    }

    @SuppressWarnings("unchecked")
    private RoleResourceAccessAuthorizer authorizerWith(StoredResourceArns service) {
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(call -> List.of(service).iterator());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        return new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, new ResourceArnBuilder(stored), conditionContext,
                new PassedRoleLookups(iamService, List.of()));
    }

    /** A refusal a session's policy alone makes names the session policy, not a permissions boundary. */
    @Test
    void aSessionPolicyThatAllowsTheActionNotIsTheRefusalsReason() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(new CallerContext(List.of(INVOKE_ANYTHING),
                """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""",
                null));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("because no session policy allows the " + ACTION));
    }

    /** A managed session policy refuses as the inline one does, and the refusal names the session policy for it too. */
    @ParameterizedTest
    @CsvSource({"Allow, s3:GetObject, because no session policy allows the " + ACTION,
            "Deny, lambda:*, with an explicit deny in a session policy"})
    void aManagedSessionPolicyIsTheRefusalsReason(String effect, String action, String reason) {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING))
                .withManagedSessionPolicies(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Action":"%s","Resource":"*"}]}"""
                        .formatted(effect, action))));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString(reason));
    }

    /** An SCP's Allow reads an incomplete ARN as it is written, so the SCP is what refuses, and the refusal says so. */
    @Test
    void anScpThatAllowsAnIncompleteArnIsTheRefusalsReason() {
        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of(INVOKE_INCOMPLETE_ARN)));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("because no service control policy allows the " + ACTION));
    }

    /** The same ARN is completed in the role's own policy, its boundary and a managed session policy, not inline. */
    @Test
    void anInlineSessionPolicyThatAllowsAnIncompleteArnIsTheRefusalsReason() {
        CallerContext limited = CallerContext.of(List.of(INVOKE_INCOMPLETE_ARN))
                .withBoundaryPolicy(INVOKE_INCOMPLETE_ARN);
        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(limited.withManagedSessionPolicies(List.of(INVOKE_INCOMPLETE_ARN)));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));

        when(iamService.resolvePrincipalContext(anyString())).thenReturn(new CallerContext(limited.identityPolicies(),
                INVOKE_INCOMPLETE_ARN, limited.boundaryPolicyDocument()));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).orElseThrow(),
                containsString("because no session policy allows the " + ACTION));
    }

    /**
     * A grant pinned to the role through aws:PrincipalArn reaches the session the service assumed directly, past its
     * permissions boundary, while one naming the role's ARN stays limited by it (IAM User Guide, "IAM role
     * principals").
     */
    @Test
    void aGrantPinnedToTheRolePassesItsBoundaryWhileOneNamingTheRoleDoesNot() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(new CallerContext(List.of(INVOKE_ANYTHING),
                null, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}"""));
        String pinned = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                "Action":"lambda:InvokeFunction","Resource":"%s",
                "Condition":{"ArnEquals":{"aws:PrincipalArn":"%s"}}}]}""".formatted(OWN_FUNCTION, ROLE);
        String namingTheRole = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                "Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(ROLE, OWN_FUNCTION);

        when(functionPolicies.getResourcePolicies("lambda", ACTION, OWN_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(pinned, ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));

        when(functionPolicies.getResourcePolicies("lambda", ACTION, OWN_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(namingTheRole, ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).orElseThrow(),
                containsString("because no permissions boundary allows the " + ACTION));
    }

    @Test
    void anExplicitDenyInASessionPolicyIsTheRefusalsReason() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(new CallerContext(List.of(INVOKE_ANYTHING),
                """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"lambda:*","Resource":"*"}]}""",
                null));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("with an explicit deny in a session policy"));
    }

    @Test
    void aKeyWhosePolicyDoesNotDelegateTheActionRefusesARoleItsOwnPoliciesAllow() {
        // "Without permission from the key policy, IAM policies that allow permissions have no effect."
        String key = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:*","Resource":"*"}]}""")));
        String delegating = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                "Action":"%s","Resource":"*"}]}""";
        when(functionPolicies.getResourcePolicies("kms", "kms:Decrypt", key))
                .thenReturn(List.of(new ResourcePolicy(delegating.formatted(ACCOUNT, "kms:DescribeKey"), ACCOUNT)));

        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()).orElseThrow(),
                containsString("because no resource-based policy allows the kms:Decrypt action"));

        when(functionPolicies.getResourcePolicies("kms", "kms:Decrypt", key))
                .thenReturn(List.of(new ResourcePolicy(delegating.formatted(ACCOUNT, "kms:Decrypt"), ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aGrantOnAKeyWhosePolicyDoesNotDelegateTheActionLetsTheRoleItNamesWithoutAPolicyOfItsOwn() {
        // "the grant allows the grantee principal to call the specified grant operations on the KMS key"
        String key = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of()));
        when(functionPolicies.getResourcePolicies("kms", "kms:Decrypt", key)).thenReturn(List.of(new ResourcePolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                "Action":"kms:DescribeKey","Resource":"*"}]}""".formatted(ACCOUNT), ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()).isPresent(), equalTo(true));

        when(functionPolicies.grantees(eq(key), eq("kms:Decrypt"), any(), any())).thenReturn(List.of(ROLE));
        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()), equalTo(Optional.empty()));
        assertThat(authorizer.refusal(ROLE, "kms:Encrypt", key, "us-east-1", Map.of()).isPresent(), equalTo(true));
    }

    @Test
    void aRequestSentAsTheRoleReachesTheGrantsItsBodyNames() {
        // A CreateGrant through a grant passes on only that grant's own operations, so its body must be read.
        String key = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of()));
        when(functionPolicies.getResourcePolicies("kms", "kms:CreateGrant", key)).thenReturn(List.of(
                new ResourcePolicy("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:DescribeKey","Resource":"*"}]}"""
                        .formatted(ACCOUNT), ACCOUNT)));
        ObjectNode createGrant = JacksonConfig.jsonMapper().createObjectNode().put("KeyId", key)
                .put("GranteePrincipal", "arn:aws:iam::" + ACCOUNT + ":role/child");
        createGrant.putArray("Operations").add("Decrypt");
        when(functionPolicies.grantees(eq(key), eq("kms:CreateGrant"), any(),
                argThat(request -> request != null && createGrant.equals(request.get()))))
                .thenReturn(List.of(ROLE));

        assertThat(authorizer.requestRefusal(ROLE, "kms:CreateGrant", SentRequest.json(createGrant), "aws",
                "us-east-1", ACCOUNT), equalTo(Optional.empty()));
        assertThat(authorizer.refusal(ROLE, "kms:CreateGrant", key, "us-east-1", Map.of()).isPresent(),
                equalTo(true));
    }

    /**
     * A request sent as the role, on a key another account holds, names a resource by a name in the role's own
     * account: the condition keys its body gives are read in the role's account, for a request the role makes and
     * for one a service makes as the role alike.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aRequestSentAsTheRoleReadsItsBodyInTheRolesAccount() {
        String keyId = "1234abcd-12ab-34cd-56ef-1234567890ab";
        String key = "arn:aws:kms:us-east-1:" + OTHER_ACCOUNT + ":key/" + keyId;
        StoredResourceArns keys = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
                return "key".equals(type) && OTHER_ACCOUNT.equals(account) ? Optional.of(key) : Optional.empty();
            }
        };
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(call -> List.of(keys).iterator());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        RoleResourceAccessAuthorizer reading = new RoleResourceAccessAuthorizer(iamService,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), providers, mock(Instance.class),
                new ResourceArnBuilder(stored), conditionContext,
                new PassedRoleLookups(iamService, List.of()));
        IamAuthorizedActions.Forwarded use = new IamAuthorizedActions.Forwarded("kms:Decrypt", "key", null, null,
                false, null, null, null);
        when(conditionContext.forwardedConditions(any(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Map.of());
        ObjectNode decrypt = JacksonConfig.jsonMapper().createObjectNode().put("KeyId", "alias/app");

        reading.namedResourceRefusal(ROLE, "kms:Decrypt", "key", keyId, OTHER_ACCOUNT, "us-east-1", decrypt);
        reading.forwardedRefusal(ROLE, use, keyId, OTHER_ACCOUNT, "us-east-1", decrypt);

        verify(conditionContext).jsonRequestConditions("kms:Decrypt", decrypt, "us-east-1", ACCOUNT);
        verify(conditionContext).forwardedConditions(use, key, "us-east-1", "aws", ACCOUNT, decrypt);
    }

    @Test
    void aRoleThatDoesNotExistIsRefused() {
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/gone";

        Optional<String> refusal = authorizer.refusal(missing, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("no identity-based policy allows the " + ACTION));
    }

    /**
     * A request a service sends as the role is checked as the same request made directly: Invoke as the
     * lambda:InvokeFunction the generated table gives it, on the function its FunctionName names. A version or alias
     * written into the name, or given as Qualifier, is part of it: AWS checks an invoke giving Qualifier on
     * function:<name>:<qualifier> (#11687).
     */
    @Test
    void aRequestSentAsTheRoleIsCheckedAsTheSameRequestMadeDirectly() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(OWN_FUNCTION))));
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", OWN_FUNCTION);

        assertThat(requestRefusal(invoke), equalTo(Optional.empty()));
        for (ObjectNode qualified : List.of(invoke.deepCopy().put("Qualifier", "live"),
                invoke.deepCopy().put("FunctionName", OWN_FUNCTION + ":live"))) {
            String refusal = requestRefusal(qualified).orElseThrow();
            assertThat(refusal, containsString("lambda:InvokeFunction"));
            assertThat(refusal, containsString(OWN_FUNCTION + ":live"));
        }
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void anExplicitDenyOnTheEffectiveAliasRefusesTheInvocation(boolean embeddedQualifier) {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"%s:live"}]}
                """.formatted(OWN_FUNCTION))));
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode()
                .put("FunctionName", embeddedQualifier ? OWN_FUNCTION + ":live" : OWN_FUNCTION);
        if (!embeddedQualifier) {
            invoke.put("Qualifier", "live");
        }

        String refusal = requestRefusal(invoke).orElseThrow();

        assertThat(refusal, containsString("with an explicit deny"));
        assertThat(refusal, containsString(OWN_FUNCTION + ":live"));
    }

    /**
     * Each resource a request sent as the role names is decided with the condition keys it gives a direct request
     * ({@link IamConditionContextResolver#withResourceContext}), so a deny on a tag of the function holds for it.
     */
    @Test
    void aRequestSentAsTheRoleIsDecidedWithTheKeysItsResourceGives() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/Environment":"prod"}}}]}""")));
        when(conditionContext.withResourceContext(any(), eq(ACTION), eq(OWN_FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/Environment", List.of("prod")));
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", OWN_FUNCTION);

        String refusal = requestRefusal(invoke).orElseThrow();

        assertThat(refusal, containsString("with an explicit deny"));
    }

    /** The role's tags reach its policies as {@code aws:PrincipalTag}, as they do for a session of the role. */
    @Test
    void theRolesTagsAreItsPrincipalTags() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:PrincipalTag/team":"blue"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).isPresent(), equalTo(true));
        iamService.findRole(ACCOUNT, "exec").orElseThrow().setTags(Map.of("team", "blue"));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    /**
     * A session of the role is an assumed role to the user guide's principal key values: {@code AssumedRole} is its
     * {@code aws:PrincipalType}, and its {@code aws:userid} is the role's id followed by the session name.
     */
    @Test
    void aSessionOfTheRoleIsAnAssumedRoleWhoseUseridIsTheRolesId() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:PrincipalType":"AssumedRole"},
                    "StringLike":{"aws:userid":"AROAEXAMPLEEXEC:*"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    /** A role IAM holds no id for gives its session no aws:userid, rather than one without the role's id. */
    @Test
    void aRoleWithoutAnIdGivesItsSessionNoUserid() {
        role.setRoleId(null);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringLike":{"aws:userid":"*"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).isPresent(), equalTo(true));
    }

    /** The organization the role's account belongs to names the role's session, as it names any of its callers. */
    @Test
    void theOrganizationOfTheRolesAccountNamesItsSession() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:PrincipalOrgID":"o-exampleorg"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).isPresent(), equalTo(true));
        when(iamService.organizationContextOf(ACCOUNT)).thenReturn(Optional.of(
                new PrincipalOrganization.OrganizationContext("o-exampleorg",
                        Map.of("Organization", Map.of("MasterAccountId", ACCOUNT)), "o-exampleorg/r-ab12/")));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aRequestForAnOperationTheTablesDoNotReadIsRefused() {
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", OWN_FUNCTION);

        Optional<String> refusal = authorizer.requestRefusal(ROLE, "lambda:NoSuchOperation", SentRequest.json(invoke),
                "aws", "us-east-1", ACCOUNT);

        assertThat(refusal, equalTo(Optional.of("the generated IAM tables read no lambda:NoSuchOperation request")));
    }

    /** A service calls IAM as the role in the Region of IAM's only endpoint, and any other service in its own. */
    @Test
    void aRolesRequestToAServiceWithOneEndpointIsMadeInItsRegion() {
        SentRequest request = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode());
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"*","Resource":"*",
                   "Condition":{"StringNotEquals":{"aws:RequestedRegion":"eu-west-1"}}}]}""")));

        assertThat(authorizer.requestRefusal(ROLE, "iam:ListUsers", request, "aws", "eu-west-1", ACCOUNT)
                .orElseThrow(), containsString("explicit deny"));
        assertThat(authorizer.requestRefusal(ROLE, "sqs:ListQueues", request, "aws", "eu-west-1", ACCOUNT),
                equalTo(Optional.empty()));
    }

    /** GetResources, which changes no tag, is decided as its own action on any resource, as the tables read it. */
    @Test
    void aRolesCallOfATaggingApiReadIsDecidedAsItsOwnAction() throws Exception {
        JsonNode request = JacksonConfig.jsonMapper().readTree("{\"ResourceTypeFilters\":[\"sqs\"]}");
        List<String> decided = new ArrayList<>();

        Optional<String> refusal = authorizer.requestRefusalAs("tag:GetResources", SentRequest.json(request), "aws",
                "us-east-1", ACCOUNT, (check, context) -> {
                    decided.add(check.action() + " on " + check.resource());
                    return Optional.empty();
                }, held -> Optional.empty());

        assertThat(refusal, equalTo(Optional.empty()));
        assertThat(decided, equalTo(List.of("tag:GetResources on *")));
    }

    private static final String QUEUE = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":q1";
    private static final String BUCKET = "arn:aws:s3:::tagged-bucket";
    private static final String TAGGING_ONLY = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":["tag:TagResources","tag:UntagResources"],"Resource":"*"}]}""";

    /**
     * A Resource Groups Tagging API write sent as a role needs, beside {@code tag:TagResources}, the tagging permission
     * of the service owning each resource it names, as the same request made directly does: a role allowed only the
     * tagging API's own actions is refused for a queue, naming the queue's action.
     */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedWithoutTheOwningServicesTagAction() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY)));

        String refusal = taggingRefusal("tag:TagResources", QUEUE, "\"Tags\":{\"team\":\"a\"}").orElseThrow();

        assertThat(refusal, containsString("sqs:TagQueue"));
        assertThat(refusal, containsString(QUEUE));
        assertThat(taggingRefusal("tag:UntagResources", QUEUE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("sqs:UntagQueue"));
    }

    @Test
    void aTaggingApiWriteAsARoleIsAllowedWithTheOwningServicesTagAction() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"sqs:TagQueue","Resource":"%s"}]}""".formatted(QUEUE))));

        assertThat(taggingRefusal("tag:TagResources", QUEUE, "\"Tags\":{\"team\":\"a\"}"),
                equalTo(Optional.empty()));
    }
    private static final String INTERFACE = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":network-interface/eni-0a1b2c3d";
    private static final String VPC = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d";

    /**
     * An EC2 resource's own keys reach the role path's check of it as they reach the direct request's: a role allowed
     * {@code ec2:CreateTags} only on its VPC's network interfaces tags one of them through the tagging API, and is
     * refused one of another VPC.
     */
    @Test
    void aTaggingApiWriteAsARoleReadsTheKeysEc2HoldsForTheResource() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                  "Condition":{"StringEquals":{"ec2:Vpc":"%s"}}}]}""".formatted(VPC))));
        when(conditionContext.withEc2EntryContext(eq("ec2:CreateTags"), eq(INTERFACE), eq("us-east-1"), eq(ACCOUNT),
                any())).thenAnswer(call -> withVpc(call.getArgument(4), VPC));
        assertThat(taggingRefusal("tag:TagResources", INTERFACE, "\"Tags\":{\"team\":\"a\"}"),
                equalTo(Optional.empty()));

        when(conditionContext.withEc2EntryContext(eq("ec2:CreateTags"), eq(INTERFACE), eq("us-east-1"), eq(ACCOUNT),
                any())).thenAnswer(call -> withVpc(call.getArgument(4), VPC + "-other"));
        assertThat(taggingRefusal("tag:TagResources", INTERFACE, "\"Tags\":{\"team\":\"a\"}").orElseThrow(),
                containsString("ec2:CreateTags"));
    }

    /** A Deny conditioned on those keys refuses the role too: without them it would match nothing. */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedByADenyOnTheKeysEc2HoldsForTheResource() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:CreateTags","Resource":"*",
                   "Condition":{"StringEquals":{"ec2:Vpc":"%s"}}}]}""".formatted(VPC))));
        when(conditionContext.withEc2EntryContext(eq("ec2:CreateTags"), eq(INTERFACE), eq("us-east-1"), eq(ACCOUNT),
                any())).thenAnswer(call -> withVpc(call.getArgument(4), VPC));

        assertThat(taggingRefusal("tag:TagResources", INTERFACE, "\"Tags\":{\"team\":\"a\"}").orElseThrow(),
                containsString("ec2:CreateTags"));
    }

    /**
     * The resource's tags reach the role path's check as they reach the direct request's: a role allowed
     * {@code ec2:DeleteTags} on an instance only while it is tagged {@code team=a} untags it through the tagging API
     * once the instance has that tag.
     */
    @Test
    void aTaggingApiWriteAsARoleReadsTheTagsOfTheResource() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DeleteTags","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"a"}}}]}""")));
        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("ec2:DeleteTags"));

        when(conditionContext.withTaggingApiResourceContext(any(), eq("ec2:DeleteTags"), eq(INSTANCE),
                eq("us-east-1"), eq(ACCOUNT))).thenReturn(List.of(Map.of("aws:ResourceTag/team", List.of("a"))));

        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]"),
                equalTo(Optional.empty()));
    }

    /** A Deny conditioned on the stored tag refuses the role too: without the tag it would match nothing. */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedByADenyOnTheTagsTheTaggingStoreKeeps() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DeleteTags","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:DeleteTags","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}]}""")));
        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]"),
                equalTo(Optional.empty()));

        when(conditionContext.withTaggingApiResourceContext(any(), eq("ec2:DeleteTags"), eq(INSTANCE),
                eq("us-east-1"), eq(ACCOUNT))).thenReturn(List.of(Map.of("aws:ResourceTag/env", List.of("prod"))));

        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("ec2:DeleteTags"));
    }

    /** A grant on a tag the tagging store alone keeps refuses: the service's own tags must allow the write too. */
    @Test
    void aTaggingApiWriteAsARoleMustBeAllowedWithEachSetOfTheResourcesTags() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DeleteTags","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"a"}}}]}""")));
        when(conditionContext.withTaggingApiResourceContext(any(), eq("ec2:DeleteTags"), eq(INSTANCE),
                eq("us-east-1"), eq(ACCOUNT))).thenReturn(List.of(Map.of(), Map.of("aws:ResourceTag/team",
                List.of("a"))));

        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("ec2:DeleteTags"));
    }

    private static Map<String, List<String>> withVpc(Map<String, List<String>> context, String vpc) {
        Map<String, List<String>> found = new LinkedHashMap<>(context);
        found.put("ec2:Vpc", List.of(vpc));
        return found;
    }

    /**
     * Any one of a type's tagging actions will do on the role path too, and every action it also needs is needed: a
     * bucket is tagged with S3's classic actions alone, and refused without reading its tags.
     */
    @Test
    void aTaggingApiWriteAsARoleTakesAnyOneOfABucketsTagActions() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["s3:PutBucketTagging","s3:GetBucketTagging"],"Resource":"%s"}]}"""
                .formatted(BUCKET))));
        assertThat(taggingRefusal("tag:TagResources", BUCKET, "\"Tags\":{\"team\":\"a\"}"),
                equalTo(Optional.empty()));

        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutBucketTagging","Resource":"%s"}]}""".formatted(BUCKET))));
        assertThat(taggingRefusal("tag:TagResources", BUCKET, "\"Tags\":{\"team\":\"a\"}").orElseThrow(),
                containsString("s3:GetBucketTagging"));
    }

    /**
     * A resource the tables give no tagging permission for refuses the whole call, which the same request made
     * directly answers in that resource's entry of {@code FailedResourcesMap}: the role path is never looser.
     */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedForAResourceTheTablesCannotMap() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""")));
        String unmapped = "arn:aws:nosuchservice:us-east-1:" + ACCOUNT + ":thing/t1";

        assertThat(taggingRefusal("tag:TagResources", unmapped, "\"Tags\":{\"k\":\"v\"}"),
                equalTo(Optional.of("the generated IAM tables give no tagging action for " + unmapped)));
    }

    /** A network interface's {@code ec2:Vpc} reaches the check, as it does for the same request made directly. */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedByADenyOnAKeyEc2HoldsForTheResource() {
        String networkInterface = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":network-interface/eni-1";
        String vpc = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-1";
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:CreateTags","Resource":"*",
                   "Condition":{"ArnEquals":{"ec2:Vpc":"%s"}}}]}""".formatted(vpc))));
        assertThat(taggingRefusal("tag:TagResources", networkInterface, "\"Tags\":{\"team\":\"a\"}"),
                equalTo(Optional.empty()));

        when(conditionContext.withEc2EntryContext(eq("ec2:CreateTags"), eq(networkInterface), eq("us-east-1"),
                eq(ACCOUNT), any())).thenReturn(Map.of("ec2:Vpc", List.of(vpc)));

        assertThat(taggingRefusal("tag:TagResources", networkInterface, "\"Tags\":{\"team\":\"a\"}").orElseThrow(),
                containsString("explicit deny"));
    }

    private Optional<String> taggingRefusal(String operation, String arn, String member) {
        return authorizer.requestRefusal(ROLE, operation, SentRequest.json(JacksonConfig.jsonMapper().readTree(
                "{\"ResourceARNList\":[\"" + arn + "\"]," + member + "}")), "aws", "us-east-1", ACCOUNT);
    }

    /**
     * The request a DynamoDB read has DynamoDB make as the role, on the customer managed key its table's record holds,
     * is decided as the role on that key, with the encryption context the table gives it: DynamoDB's
     * {@code kms:Decrypt}.
     */
    @Test
    void aHeldUseIsDecidedAsTheRoleOnTheKeyTheTablesRecordHolds() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));

        String refusal = held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE).orElseThrow();

        assertThat(refusal, equalTo("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/exec is not authorized to "
                + "perform: kms:Decrypt on resource: " + TABLE_KEY + " because no identity-based policy allows the "
                + "kms:Decrypt action"));
        verify(conditionContext).forwardedConditions(eq(READ_HELD_USE.use()), eq(TABLE_KEY), eq("us-east-1"),
                eq("aws"), eq(ACCOUNT), argThat(request -> request.path("EncryptionContext")
                        .path("aws:dynamodb:tableName").asString().equals("orders")
                        && request.path("EncryptionContext").path("aws:dynamodb:subscriberId").asString()
                        .equals(ACCOUNT)));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s"}]}"""
                .formatted(TABLE_KEY))));
        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.empty()));
    }

    /** An index lies in its table, whose key the request is made on. */
    @Test
    void aHeldUseOnAnIndexIsDecidedOnItsTablesKey() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));

        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE + "/index/by-date").orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));
    }

    /** A key KMS no longer acts on (disabled, or pending deletion) is refused whatever the role's policies say. */
    @Test
    void aHeldUseOnAKeyKmsNoLongerActsOnIsRefused() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:*","Resource":"*"}]}""")));
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(false));

        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.of("User: arn:aws:sts::"
                + ACCOUNT + ":assumed-role/exec is not authorized to perform: kms:Decrypt on resource: " + TABLE_KEY)));
    }

    /**
     * A request decided as its caller decides each check has the request its service makes to KMS as that caller on
     * its table's customer managed key decided by the decision it gives for such requests: on the key, in the table's
     * account and Region, with the keys and body of DynamoDB's request, usable or not as KMS holds it.
     */
    @Test
    void aRequestDecidedAsItsCallerHasWhatItsServiceAsksOfKmsDecidedTheSameWay() {
        SentRequest read = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE));
        List<RoleResourceAccessAuthorizer.HeldRequest> asked = new ArrayList<>();
        RoleResourceAccessAuthorizer.HeldDecision refusing = held -> {
            asked.add(held);
            return Optional.of("refused " + held.target());
        };

        assertThat(authorizerOver(TableKeyFixtures.keys(true)).requestRefusalAs("dynamodb:GetItem", read, "aws",
                "us-east-1", ACCOUNT, (check, context) -> Optional.empty(), refusing),
                equalTo(Optional.of("refused " + TABLE_KEY)));
        RoleResourceAccessAuthorizer.HeldRequest held = asked.getFirst();
        assertThat(List.of(held.use().action(), held.target(), held.account(), held.region()),
                equalTo(List.of("kms:Decrypt", TABLE_KEY, ACCOUNT, "us-east-1")));
        assertThat(held.usable(), equalTo(true));
        assertThat(held.request().path("EncryptionContext").path("aws:dynamodb:tableName").asString(),
                equalTo("orders"));

        asked.clear();
        authorizerOver(TableKeyFixtures.keys(false)).requestRefusalAs("dynamodb:GetItem", read, "aws", "us-east-1",
                ACCOUNT, (check, context) -> Optional.empty(), refusing);
        assertThat(asked.getFirst().usable(), equalTo(false));
        assertThat(asked.getFirst().context(), equalTo(Map.of()));
    }

    /**
     * A table under a key of another manager (the AWS managed key), or whose record holds no key, has nothing decided,
     * and KMS is not asked for a key the record does not hold.
     */
    @Test
    void aHeldUseNeedsNothingOnATableHoldingNoCustomerManagedKey() {
        StoredResourceArns keys = TableKeyFixtures.keys(true);
        when(keys.recorded(TABLE_KEY, READ_HELD_USE.managerMember())).thenReturn(Optional.of("AWS"));
        RoleResourceAccessAuthorizer held = authorizerOver(keys);
        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.empty()));

        StoredResourceArns kms = TableKeyFixtures.keys(true);
        RoleResourceAccessAuthorizer unencrypted = authorizerOver(kms, TableKeyFixtures.tables(false));
        assertThat(unencrypted.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.empty()));
        verify(kms, never()).findInAccount(any(), any(), any(), any());
    }

    /**
     * An operation with errors of its own for KMS's (Kinesis's {@code KMSDisabledException} and
     * {@code KMSNotFoundException}) has the role refused in KMS's words where KMS will not use the key the stream's
     * record holds, or holds it no longer.
     */
    @Test
    void aHeldUseOfAStreamWhoseKeyKmsDoesNotActOnIsRefusedInItsWords() {
        String stream = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
        IamAuthorizedActions.HeldUse read = IamAuthorizedActions.heldUses("kinesis:GetRecords").getFirst();
        StoredResourceArns streams = mock(StoredResourceArns.class);
        when(streams.recordedValues(stream, List.of("KeyId"))).thenReturn(Map.of("KeyId", List.of("data")));
        StoredResourceArns kms = mock(StoredResourceArns.class);
        when(kms.missingError("key", "data", ACCOUNT, "us-east-1"))
                .thenReturn(Optional.of(new AwsException("NotFoundException", "Invalid keyId 'data'", 400)));
        ResourceArnBuilder arns = mock(ResourceArnBuilder.class);
        when(arns.storedResourceArns("kinesis")).thenReturn(streams);
        when(arns.storedResourceArns("kms")).thenReturn(kms);
        when(arns.forwardedService(any())).thenCallRealMethod();
        when(arns.heldRefusal(any(), any())).thenCallRealMethod();
        RoleResourceAccessAuthorizer held = authorizerWith(arns);

        assertThat(held.heldUseRefusal(ROLE, read, stream), equalTo(Optional.of("Invalid keyId 'data'")));

        when(kms.findInAccount("key", List.of("data"), ACCOUNT, "us-east-1")).thenReturn(Optional.of(TABLE_KEY));
        when(kms.unusableError(TABLE_KEY))
                .thenReturn(Optional.of(new AwsException("DisabledException", TABLE_KEY + " is disabled.", 400)));
        assertThat(held.heldUseRefusal(ROLE, read, stream), equalTo(Optional.of(TABLE_KEY + " is disabled.")));
    }

    /**
     * A request sent as the role also needs what the same request made directly has its service ask of another as the
     * caller, on what the records of the resources it names hold: DynamoDB's {@code kms:Decrypt} on the customer
     * managed key of the table a GetItem reads.
     */
    @Test
    void aRequestSentAsTheRoleNeedsWhatItsServiceAsksOnTheTablesKey() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));
        String readTable = allowing("dynamodb:GetItem", TABLE);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(readTable)));
        SentRequest get = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE));

        assertThat(held.requestRefusal(ROLE, "dynamodb:GetItem", get, "aws", "us-east-1", ACCOUNT).orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));

        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(readTable, allowing("kms:Decrypt", TABLE_KEY))));
        assertThat(held.requestRefusal(ROLE, "dynamodb:GetItem", get, "aws", "us-east-1", ACCOUNT),
                equalTo(Optional.empty()));
    }

    /**
     * A request sent as the role that has its service create a service-linked role the account has none of yet needs
     * the role's {@code iam:CreateServiceLinkedRole} on it, with the {@code iam:AWSServiceName} IAM reads from the
     * request, as the same request made directly does: DynamoDB's Contributor Insights role on an
     * {@code UpdateContributorInsights} enabling it.
     */
    @Test
    void aRequestSentAsTheRoleNeedsTheServiceLinkedRoleItsServiceCreates() {
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/aws-service-role/" + created.principal() + "/"
                + created.role();
        when(iamService.serviceLinkedRoleArn(created.principal())).thenReturn(roleArn);
        when(conditionContext.createdRoleConditions(created))
                .thenReturn(Map.of("iam:AWSServiceName", List.of(created.principal())));
        String update = allowing("dynamodb:UpdateContributorInsights", TABLE);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(update)));
        SentRequest enable = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE)
                .put("ContributorInsightsAction", "ENABLE"));

        assertThat(authorizer.requestRefusal(ROLE, "dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT).orElseThrow(), containsString(created.action() + " on resource: " + roleArn));

        String createFor = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s",
                  "Condition":{"StringEquals":{"iam:AWSServiceName":"%s"}}}]}"""
                .formatted(created.action(), roleArn, created.principal());
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(update, createFor)));
        assertThat(authorizer.requestRefusal(ROLE, "dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT), equalTo(Optional.empty()));
    }

    /**
     * A request decided as its caller decides each check, as an API Gateway integration passing its caller through
     * decides the signer's, has that decision asked for the service-linked role its service creates too, so a caller
     * refused {@code iam:CreateServiceLinkedRole} on it is refused the request.
     */
    @Test
    void aRequestDecidedAsItsCallerHasTheServiceLinkedRoleItsServiceCreatesDecidedTheSameWay() {
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/aws-service-role/" + created.principal() + "/"
                + created.role();
        when(iamService.serviceLinkedRoleArn(created.principal())).thenReturn(roleArn);
        SentRequest enable = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE)
                .put("ContributorInsightsAction", "ENABLE"));
        List<String> asked = new ArrayList<>();
        RoleResourceAccessAuthorizer.CheckDecision refusingRoles = (check, context) -> {
            asked.add(check.action() + " " + check.resource());
            return created.action().equals(check.action()) ? Optional.of("refused " + check.resource())
                    : Optional.empty();
        };

        assertThat(authorizer.requestRefusalAs("dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT, refusingRoles, held -> Optional.empty()), equalTo(Optional.of("refused " + roleArn)));
        assertThat(asked.getLast(), equalTo(created.action() + " " + roleArn));

        when(iamService.serviceLinkedRole(created.principal())).thenReturn(Optional.of(new IamRole()));
        assertThat(authorizer.requestRefusalAs("dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT, refusingRoles, held -> Optional.empty()), equalTo(Optional.empty()));
    }

    /**
     * A request sent as the role with the roles it passes looked up, as EventBridge Scheduler and EventBridge V2 send
     * theirs, needs what its service asks on what the records of its resources hold too: Kinesis's
     * {@code kms:GenerateDataKey} on the customer managed key of the stream a PutRecord writes to.
     */
    @Test
    void aRequestSentAsTheRoleWithItsPassedRolesNeedsWhatItsServiceAsksOnTheStreamsKey() {
        String stream = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
        String key = TABLE_KEY;
        IamAuthorizedActions.HeldUse put = IamAuthorizedActions.heldUses("kinesis:PutRecord").getFirst();
        StoredResourceArns streams = mock(StoredResourceArns.class);
        when(streams.namespace()).thenReturn("kinesis");
        when(streams.recordedValues(stream, List.of(put.held()))).thenReturn(Map.of(put.held(), List.of(key)));
        StoredResourceArns keys = mock(StoredResourceArns.class);
        when(keys.namespace()).thenReturn("kms");
        when(keys.findInAccount("key", List.of(key), ACCOUNT, "us-east-1")).thenReturn(Optional.of(key));
        when(keys.recorded(key, put.managerMember())).thenReturn(Optional.of(put.manager()));
        when(keys.usable(key)).thenReturn(true);
        RoleResourceAccessAuthorizer held = authorizerWith(TableKeyFixtures.builder(streams, keys));
        String write = allowing("kinesis:PutRecord", stream);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(write)));
        SentRequest putRecord = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("StreamARN", stream)
                .put("PartitionKey", "p").put("Data", "aGk="));

        assertThat(held.requestRefusal(ROLE, "kinesis:PutRecord", putRecord, "aws", "us-east-1", ACCOUNT)
                .orElseThrow(), containsString("kms:GenerateDataKey on resource: " + key));

        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(write, allowing("kms:GenerateDataKey", key))));
        assertThat(held.requestRefusal(ROLE, "kinesis:PutRecord", putRecord, "aws", "us-east-1", ACCOUNT),
                equalTo(Optional.empty()));
    }

    /** A service-linked role the account already has is not created again, so the role needs nothing for it. */
    @Test
    void aRequestSentAsTheRoleNeedsNothingForAServiceLinkedRoleTheAccountHas() {
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        when(iamService.serviceLinkedRole(created.principal())).thenReturn(Optional.of(new IamRole()));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(
                allowing("dynamodb:UpdateContributorInsights", TABLE))));
        SentRequest enable = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE)
                .put("ContributorInsightsAction", "ENABLE"));

        assertThat(authorizer.requestRefusal(ROLE, "dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT), equalTo(Optional.empty()));
        verify(iamService, never()).serviceLinkedRoleArn(anyString());
    }

    private static String allowing(String action, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource);
    }

    /**
     * A request a service makes as the role while an operation it serves for the role runs (an import reading its
     * source as the role a Step Functions task acts as) is decided for the role as a call the service makes for its
     * principal, called via the service the table says makes it.
     */
    @Test
    void aRequestItsServiceMakesAsTheRoleWhileItRunsIsDecidedCalledViaThatService() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
                "Condition":{"ForAnyValue:StringEquals":{"aws:CalledVia":"dynamodb.amazonaws.com"},
                "Bool":{"aws:ViaAWSService":"true"}}}]}""")));
        IamEnforcementFilter.CallerRequestCheck check = authorizer.requestCheck(ROLE, "us-east-1");

        assertThat(check.refusal("dynamodb", "s3:GetObject", "arn:aws:s3:::data/in/f"), equalTo(Optional.empty()));
        assertThat(check.refusal(null, "s3:GetObject", "arn:aws:s3:::data/in/f").orElseThrow(),
                containsString("s3:GetObject on resource: arn:aws:s3:::data/in/f"));
        verify(conditionContext, atLeastOnce()).withResourceContext(any(), eq("s3:GetObject"),
                eq("arn:aws:s3:::data/in/f"));
    }

    /**
     * A request S3 makes to KMS as the role for an object an import reads is decided for the role on the key KMS holds
     * under the name given, called via the service asking and then S3, with the keys its use gives it.
     */
    @Test
    void aRequestS3MakesToKmsAsTheRoleIsDecidedOnTheKeyItHolds() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));
        IamEnforcementFilter.ForwardedRequestCheck check = held.forwardedRequestCheck(ROLE);

        assertThat(check.refusal("dynamodb", DECRYPT_THROUGH_S3, TABLE_KEY, null, "us-east-1", null).orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));
        verify(conditionContext).forwardedConditions(DECRYPT_THROUGH_S3, TABLE_KEY, "us-east-1", "aws", ACCOUNT, null);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s",
                "Condition":{"StringEquals":{"aws:CalledViaFirst":"dynamodb.amazonaws.com",
                "aws:CalledViaLast":"s3.amazonaws.com"}}}]}""".formatted(TABLE_KEY))));
        assertThat(check.refusal("dynamodb", DECRYPT_THROUGH_S3, TABLE_KEY, null, "us-east-1", null),
                equalTo(Optional.empty()));
    }

    /**
     * A key KMS holds but no longer acts on is refused whatever the role's policies say, and a name KMS holds nothing
     * under is not checked, as the signer's check decides them.
     */
    @Test
    void aRequestS3MakesToKmsAsTheRoleOnAKeyKmsDoesNotActOnIsRefused() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:*","Resource":"*"}]}""")));

        assertThat(authorizerOver(TableKeyFixtures.keys(false)).forwardedRequestCheck(ROLE)
                .refusal("dynamodb", DECRYPT_THROUGH_S3, TABLE_KEY, null, "us-east-1", null), equalTo(Optional.of(
                "User: arn:aws:sts::" + ACCOUNT + ":assumed-role/exec is not authorized to perform: kms:Decrypt on "
                        + "resource: " + TABLE_KEY)));
        assertThat(authorizerOver(TableKeyFixtures.keys(true)).forwardedRequestCheck(ROLE)
                .refusal("dynamodb", DECRYPT_THROUGH_S3, "alias/none", null, "us-east-1", null),
                equalTo(Optional.empty()));
    }

    /**
     * What a service checks again of the role while an operation runs is the role's call on the resource and the
     * request the operation makes on what the resource holds, as a call the role makes through it decides them.
     */
    @Test
    void whatItsServiceChecksAgainOfTheRoleIsDecidedAsTheRolesCall() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));
        IamEnforcementFilter.OperationRecheck recheck = held.operationRecheck(ROLE, "us-east-1");

        assertThat(recheck.action("dynamodb:ImportTable", TABLE).orElseThrow(),
                containsString("dynamodb:ImportTable on resource: " + TABLE));
        assertThat(recheck.held(READ_HELD_USE, TABLE).orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["dynamodb:ImportTable",
                "kms:Decrypt"],"Resource":"*"}]}""")));
        assertThat(recheck.action("dynamodb:ImportTable", TABLE), equalTo(Optional.empty()));
        assertThat(recheck.held(READ_HELD_USE, TABLE), equalTo(Optional.empty()));
    }

    /** This test's authorizer, over DynamoDB holding {@link #TABLE} under {@link #TABLE_KEY} and {@code keys}. */
    private RoleResourceAccessAuthorizer authorizerOver(StoredResourceArns keys) {
        return authorizerOver(keys, TableKeyFixtures.tables(true));
    }

    private RoleResourceAccessAuthorizer authorizerOver(StoredResourceArns keys, StoredResourceArns tables) {
        return authorizerWith(TableKeyFixtures.builder(tables, keys));
    }

    @SuppressWarnings("unchecked")
    private RoleResourceAccessAuthorizer authorizerWith(ResourceArnBuilder arns) {
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        return new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, mock(Instance.class), arns, conditionContext, new PassedRoleLookups(null, List.of()));
    }
    private static final String INSTANCE = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-0123456789abcdef0";

    private Optional<String> requestRefusal(ObjectNode invoke) {
        return authorizer.requestRefusal(ROLE, "lambda:Invoke", SentRequest.json(invoke), "aws", "us-east-1",
                ACCOUNT);
    }

    // The roles of the task definition a request starts are passed to the task, so the role the call is made as needs
    // iam:PassRole on each, though the request names neither.
    @Test
    void aRunTaskNeedsPassRoleOnTheRolesOfItsTaskDefinition() throws Exception {
        String taskRole = "arn:aws:iam::" + ACCOUNT + ":role/task";
        String executionRole = "arn:aws:iam::" + ACCOUNT + ":role/execution";
        RoleResourceAccessAuthorizer starting = findingPassedRoles(new PassedRoleLookup() {
            @Override
            public List<String> taskDefinitionRoles(String kind, String reference, String region) {
                return "nightly:1".equals(reference) ? List.of(taskRole, executionRole) : List.of();
            }
        });
        SentRequest runTask = SentRequest.json(JacksonConfig.jsonMapper().readTree("""
                {"cluster":"default","taskDefinition":"nightly:1"}"""));

        allowed("ecs:RunTask", "*");
        assertThat(starting.requestRefusal(ROLE, "ecs:RunTask", runTask, "aws", "us-east-1", ACCOUNT).orElse(""),
                allOf(containsString("iam:PassRole"), containsString(taskRole)));

        allowed("ecs:RunTask", "*", "iam:PassRole", taskRole);
        assertThat(starting.requestRefusal(ROLE, "ecs:RunTask", runTask, "aws", "us-east-1", ACCOUNT).orElse(""),
                allOf(containsString("iam:PassRole"), containsString(executionRole)));

        allowed("ecs:RunTask", "*", "iam:PassRole", taskRole, "iam:PassRole", executionRole);
        assertThat(starting.requestRefusal(ROLE, "ecs:RunTask", runTask, "aws", "us-east-1", ACCOUNT),
                equalTo(Optional.empty()));
    }

    // A Query request passes the role its instance profile holds, which only IAM can name.
    @Test
    void aQueryRequestNeedsPassRoleOnTheRoleOfItsInstanceProfile() {
        InstanceProfile profile = new InstanceProfile();
        profile.setRoleNames(List.of("exec"));
        when(iamService.findInstanceProfile(ACCOUNT, "workers")).thenReturn(Optional.of(profile));
        MultivaluedMap<String, String> associate = new MultivaluedHashMap<>();
        associate.putSingle("InstanceId", "i-0123456789abcdef0");
        associate.putSingle("IamInstanceProfile.Name", "workers");

        List<String> checked = new ArrayList<>();
        Optional<String> refusal = authorizer.requestRefusalAsForm("ec2:AssociateIamInstanceProfile", associate,
                "aws", "us-east-1", ACCOUNT, (check, context) -> {
                    checked.add(check.action() + " on " + check.resource());
                    return Optional.empty();
                });

        assertThat(refusal, equalTo(Optional.empty()));
        assertThat(checked, hasItem("iam:PassRole on " + ROLE));
    }

    /** The authorizer, {@code services} finding the roles a request passes. */
    @SuppressWarnings("unchecked")
    private RoleResourceAccessAuthorizer findingPassedRoles(PassedRoleLookup services) {
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        return new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, new ResourceArnBuilder(), conditionContext,
                new PassedRoleLookups(iamService, List.of(services)));
    }

    /** Gives the role a policy allowing each action on the resource after it. */
    private void allowed(String... grants) {
        List<String> policies = new ArrayList<>();
        for (int i = 0; i < grants.length; i += 2) {
            policies.add("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                    .formatted(grants[i], grants[i + 1]));
        }
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(policies));
    }

    // A role's Deny conditioned on a key a request part carries refuses the call a service makes as the role, a
    // scheduled RunTask, as it refuses the same request made directly.
    @Test
    void aRequestPartConditionedDenyRefusesTheRunTaskAServiceMakesAsTheRole() throws Exception {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"ecs:RunTask","Resource":"*",
                   "Condition":{"StringEquals":{"aws:RequestTag/team":"red"}}}]}""")));
        when(conditionContext.jsonPartConditions(anyString(), eq("ecs:RunTask"), any(), any(), anyString(),
                anyString())).thenReturn(Map.of("aws:RequestTag/team", List.of("red")));
        ObjectNode runTask = (ObjectNode) JacksonConfig.jsonMapper().readTree("""
                {"cluster":"default","taskDefinition":"nightly:1"}""");

        Optional<String> refusal = authorizer.requestRefusal(ROLE, "ecs:RunTask", SentRequest.json(runTask), "aws",
                "us-east-1", ACCOUNT);

        assertThat(refusal.orElse(""), containsString("ecs:RunTask"));
    }

    @Test
    void aDeleteItemDenyRefusesTheTransactionThatContainsIt() throws Exception {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":"dynamodb:*","Resource":"*"},
                  {"Effect":"Deny","Action":"dynamodb:DeleteItem","Resource":"*"}]}""")));

        Optional<String> refusal = transactionRefusal();

        assertThat(refusal.isPresent(), equalTo(true));
        assertThat(refusal.orElseThrow(), containsString("dynamodb:DeleteItem"));
    }

    @Test
    void aTransactionNeedsItsItemPermissionsWithoutAnInventedOuterPermission() throws Exception {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":["dynamodb:PutItem","dynamodb:DeleteItem"],
                  "Resource":"*"}]}""")));

        assertThat(transactionRefusal(), equalTo(Optional.empty()));
    }

    @Test
    void aDeleteDenyConditionOnTheEnclosingTransactionIsPreserved() throws Exception {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":"dynamodb:*","Resource":"*"},
                  {"Effect":"Deny","Action":"dynamodb:DeleteItem","Resource":"*",
                   "Condition":{"StringEquals":{"dynamodb:EnclosingOperation":"TransactWriteItems"}}}]}""")));

        assertThat(transactionRefusal().isPresent(), equalTo(true));
    }

    // Each entry of a PutEvents sent as the role is decided with its own source, as a direct PutEvents' entries are:
    // a role allowed one source is refused a call whose second entry is of another, and makes one whose entries are
    // all of it. The check itself carries the sources of every entry together.
    @Test
    void eachEntryOfAPutEventsIsDecidedWithItsOwnSource() throws Exception {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":"events:PutEvents","Resource":"*",
                  "Condition":{"StringEquals":{"events:source":"allowed.source"}}}]}""")));
        JsonNode mixed = putEvents("allowed.source", "other.source");
        JsonNode allowed = putEvents("allowed.source", "allowed.source");
        when(conditionContext.requestContexts(eq("events:PutEvents"), eq(SentRequest.json(mixed)),
                anyString(), anyString(),
                anyString())).thenReturn(List.of(Map.of("events:source", List.of("allowed.source")),
                        Map.of("events:source", List.of("other.source"))));
        when(conditionContext.requestContexts(eq("events:PutEvents"), eq(SentRequest.json(allowed)),
                anyString(), anyString(),
                anyString())).thenReturn(List.of(Map.of("events:source", List.of("allowed.source")),
                        Map.of("events:source", List.of("allowed.source"))));

        Optional<String> refusal = authorizer.requestRefusal(ROLE, "events:PutEvents", SentRequest.json(mixed), "aws",
                "us-east-1", ACCOUNT);

        assertThat(refusal.isPresent(), equalTo(true));
        assertThat(refusal.orElseThrow(), containsString("events:PutEvents"));
        assertThat(authorizer.requestRefusal(ROLE, "events:PutEvents", SentRequest.json(allowed), "aws", "us-east-1",
                ACCOUNT), equalTo(Optional.empty()));
    }

    // An entry giving no source is decided with none, whatever the other entries give.
    @Test
    void anEntryOfAPutEventsGivingNoSourceIsDecidedWithNone() throws Exception {
        JsonNode request = JacksonConfig.jsonMapper().readTree("""
                {"Entries":[{"Source":"allowed.source","DetailType":"checked","Detail":"{}"},
                            {"DetailType":"checked","Detail":"{}"}]}""");
        when(conditionContext.requestContexts(eq("events:PutEvents"), eq(SentRequest.json(request)),
                anyString(), anyString(),
                anyString())).thenReturn(List.of(Map.of("events:source", List.of("allowed.source")), Map.of()));
        List<Map<String, List<String>>> decided = new ArrayList<>();

        authorizer.requestRefusalAs("events:PutEvents", SentRequest.json(request), "aws", "us-east-1", ACCOUNT,
                (check, context) -> {
                    decided.add(context);
                    return Optional.empty();
                }, held -> Optional.empty());

        assertThat(decided.stream().map(context -> context.get("events:source")).toList(),
                equalTo(Arrays.asList(List.of("allowed.source"), null)));
    }

    // Only a key read from a field of each entry of a list AWS authorizes entry by entry is an entry's own. Sets the
    // request gives that differ in another key, as tags an entry carried would, leave the check its own value of it.
    @Test
    void aTagKeyTheRequestsSetsDifferInKeepsTheChecksOwnValue() throws Exception {
        JsonNode request = JacksonConfig.jsonMapper().readTree("""
                {"applicationId":"a","executionRoleArn":"arn:aws:iam::%s:role/job","tags":{"team":"data"}}"""
                .formatted(ACCOUNT));
        when(conditionContext.requestContexts(eq("emr-serverless:StartJobRun"), eq(SentRequest.json(request)),
                anyString(), anyString(), anyString())).thenReturn(List.of(Map.of("aws:RequestTag/team", List.of("entry-one")),
                        Map.of("aws:RequestTag/team", List.of("entry-two"))));
        List<Map<String, List<String>>> decided = new ArrayList<>();

        authorizer.requestRefusalAs("emr-serverless:StartJobRun", SentRequest.json(request), "aws", "us-east-1",
                ACCOUNT, (check, context) -> {
                    if ("emr-serverless:StartJobRun".equals(check.action())) {
                        decided.add(context);
                    }
                    return Optional.empty();
                }, held -> Optional.empty());

        assertThat(decided.stream().map(context -> context.get("aws:RequestTag/team")).toList(),
                equalTo(List.of(List.of("data"), List.of("data"))));
    }

    // The sets of keys a check has are read once for an integration's call and a state machine's task: each set a
    // PutEvents gives holds its entry's source alone, and an entry giving none holds none, whatever the check
    // carries of every entry together.
    @Test
    void theSetsOfKeysACheckHasHoldEachEntrysOwnSource() throws Exception {
        JsonNode request = JacksonConfig.jsonMapper().readTree("""
                {"Entries":[{"Source":"allowed.source","DetailType":"checked","Detail":"{}"},
                            {"DetailType":"checked","Detail":"{}"}]}""");
        when(conditionContext.requestContexts(eq("events:PutEvents"), eq(SentRequest.json(request)), anyString(),
                anyString(), anyString())).thenReturn(List.of(Map.of("events:source", List.of("allowed.source")),
                        Map.of()));
        RequestChecks.Check check = new RequestChecks.Check("events:PutEvents", "*",
                Map.of("events:source", List.of("allowed.source"), "aws:RequestTag/team", List.of("data")));

        List<Map<String, List<String>>> sets = authorizer.checkContexts("events:PutEvents", SentRequest.json(request),
                "us-east-1", ACCOUNT, check);

        assertThat(sets.stream().map(set -> set.get("events:source")).toList(),
                equalTo(Arrays.asList(List.of("allowed.source"), null)));
        assertThat(sets.stream().map(set -> set.get("aws:RequestTag/team")).toList(),
                equalTo(List.of(List.of("data"), List.of("data"))));
    }

    // The keys an entry holds alone are those the request condition key table reads from its entry list's fields.
    @Test
    void anEntrysOwnKeysAreThoseReadFromItsEntryListsFields() {
        assertThat(IamConditionContextResolver.entryKeys("events:PutEvents"),
                equalTo(Set.of("events:source", "events:detail-type")));
        assertThat(IamConditionContextResolver.entryKeys("emr-serverless:StartJobRun"), equalTo(Set.of()));
    }

    // A Query request is read for the keys its request carries by its parameters' first values, and keeps the keys
    // its own parameters give the check.
    @Test
    void aQueryRequestIsReadForItsKeysByItsParametersFirstValues() {
        String topic = "arn:aws:sns:us-east-1:" + ACCOUNT + ":orders";
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.put("TopicArn", List.of(topic));
        form.put("Protocol", List.of("email", "unread"));
        SentRequest members = new SentRequest(null, Map.of("TopicArn", topic, "Protocol", "email"));
        when(conditionContext.requestContexts("sns:Subscribe", members, topic, "us-east-1", ACCOUNT))
                .thenReturn(List.of(Map.of("sns:Endpoint", List.of("found"))));
        List<Map<String, List<String>>> decided = new ArrayList<>();

        authorizer.requestRefusalAsForm("sns:Subscribe", form, "aws", "us-east-1", ACCOUNT, (check, context) -> {
            decided.add(context);
            return Optional.empty();
        });

        verify(conditionContext).requestContexts("sns:Subscribe", members, topic, "us-east-1", ACCOUNT);
        assertThat(decided.size(), equalTo(1));
        assertThat(decided.getFirst().get("sns:Endpoint"), equalTo(List.of("found")));
        assertThat(decided.getFirst().get("sns:Protocol"), equalTo(List.of("email")));
    }

    // A Query request carried as a SentRequest is decided as the same request is by its original parameters: the same
    // check, with the keys its parameters give it.
    @Test
    void aQueryRequestCarriedAsASentRequestIsDecidedAsTheSameRequestIs() {
        String topic = "arn:aws:sns:us-east-1:" + ACCOUNT + ":orders";
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.put("TopicArn", List.of(topic));
        form.put("Protocol", List.of("email", "unread"));
        List<Map.Entry<String, Map<String, List<String>>>> byParameters = new ArrayList<>();
        List<Map.Entry<String, Map<String, List<String>>>> carried = new ArrayList<>();

        authorizer.requestRefusalAsForm("sns:Subscribe", form, "aws", "us-east-1", ACCOUNT, (check, context) -> {
            byParameters.add(Map.entry(check.action() + " on " + check.resource(), context));
            return Optional.empty();
        });
        authorizer.requestRefusalAs("sns:Subscribe", SentRequest.form(form), "aws", "us-east-1", ACCOUNT,
                (check, context) -> {
                    carried.add(Map.entry(check.action() + " on " + check.resource(), context));
                    return Optional.empty();
                }, held -> Optional.empty());

        assertThat(carried, equalTo(byParameters));
        assertThat(carried.size(), equalTo(1));
        assertThat(carried.getFirst().getKey(), equalTo("sns:Subscribe on " + topic));
        assertThat(carried.getFirst().getValue().get("sns:Protocol"), equalTo(List.of("email")));
    }

    // A transaction item's keys are read by one reader, where the checks are made and where each is decided, its
    // table found in the account the request is made for.
    @Test
    void aTransactionItemsKeysAreReadInTheAccountTheRequestIsMadeFor() throws Exception {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":"dynamodb:*","Resource":"*"}]}""")));

        assertThat(transactionRefusal(), equalTo(Optional.empty()));

        verify(conditionContext, atLeastOnce()).jsonPartConditions(eq("dynamodb:PutItem"),
                eq("dynamodb:TransactWriteItems"), any(), any(), eq("us-east-1"), eq(ACCOUNT));
        verify(conditionContext, never()).requestPartConditions(anyString(), anyString(), any(), any(), anyString());
    }

    private static JsonNode putEvents(String first, String second) throws Exception {
        return JacksonConfig.jsonMapper().readTree("""
                {"Entries":[{"Source":"%s","DetailType":"checked","Detail":"{}"},
                            {"Source":"%s","DetailType":"checked","Detail":"{}"}]}""".formatted(first, second));
    }

    // A create whose tags need either of two tagging actions is made by a role allowed either one, as the same
    // request made directly is, also when the other is denied; a role allowed neither is refused as for the first.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"logs:TagLogGroup\" | | true",
        "\"logs:TagResource\" | | true",
        "\"logs:TagResource\" | logs:TagLogGroup | true",
        "\"logs:PutRetentionPolicy\" | | false",
        "\"logs:TagResource\",\"logs:TagLogGroup\" | logs:Tag* | false"})
    void aTaggedCreateNeedsEitherOfItsTaggingActions(String granted, String denied, boolean allowed) throws Exception {
        String deny = denied == null ? "" : ",{\"Effect\":\"Deny\",\"Action\":\"" + denied + "\",\"Resource\":\"*\"}";
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(
                "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[\"logs:CreateLogGroup\"," + granted
                        + "],\"Resource\":\"*\"}" + deny + "]}")));

        Optional<String> refusal = taggedLogGroupRefusal();

        assertThat(refusal.isEmpty(), equalTo(allowed));
        if (!allowed) {
            assertThat(refusal.orElseThrow(), containsString("logs:TagResource"));
        }
    }

    // The create's own action is needed whatever tagging action the role has.
    @Test
    void aTaggedCreateStillNeedsItsOwnAction() throws Exception {
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":["logs:TagResource","logs:TagLogGroup"],"Resource":"*"}]}""")));

        Optional<String> refusal = taggedLogGroupRefusal();

        assertThat(refusal.isPresent(), equalTo(true));
        assertThat(refusal.orElseThrow(), containsString("logs:CreateLogGroup"));
    }

    private Optional<String> taggedLogGroupRefusal() throws Exception {
        return authorizer.requestRefusal(ROLE, "logs:CreateLogGroup", SentRequest.json(JacksonConfig.jsonMapper()
                .readTree("""
                {"logGroupName":"orders","tags":{"team":"data"}}""")), "aws", "us-east-1", ACCOUNT);
    }

    private Optional<String> transactionRefusal() throws Exception {
        return authorizer.requestRefusal(ROLE, "dynamodb:TransactWriteItems", SentRequest.json(JacksonConfig
                .jsonMapper().readTree("""
                {"TransactItems":[{"Put":{"TableName":"aaa"}},{"Delete":{"TableName":"bbb"}}]}""")),
                "aws", "us-east-1", ACCOUNT);
    }

    /**
     * An S3 request a service sends as the role, a Scheduler or EventBridge v2 universal target's, is the SDK's input
     * as JSON, not a request with headers: it carries in {@code ACL} the {@code s3:x-amz-acl} a direct PutObject
     * carries in {@code x-amz-acl}, so a deny on that key's value holds for it, and not for another value.
     */
    @Test
    void aDenyOnTheCannedAclOfAPutObjectHoldsForOneSentAsJson() {
        RoleResourceAccessAuthorizer reading = readingRequestKeys(denying("s3:PutObject", "s3:x-amz-acl",
                "public-read"));

        String refusal = s3Refusal(reading, "s3:PutObject", putObject().put("ACL", "public-read")).orElseThrow();
        assertThat(refusal, containsString("s3:PutObject"));
        assertThat(refusal, containsString("with an explicit deny"));
        assertThat(s3Refusal(reading, "s3:PutObject", putObject().put("ACL", "private")), equalTo(Optional.empty()));
    }

    /** The encryption a PutObject sent as JSON asks for is its {@code ServerSideEncryption}, its header's member. */
    @Test
    void aDenyOnTheEncryptionOfAPutObjectHoldsForOneSentAsJson() {
        RoleResourceAccessAuthorizer reading = readingRequestKeys(denying("s3:PutObject",
                "s3:x-amz-server-side-encryption", "AES256"));

        assertThat(s3Refusal(reading, "s3:PutObject", putObject().put("ServerSideEncryption", "AES256"))
                .orElseThrow(), containsString("with an explicit deny"));
        assertThat(s3Refusal(reading, "s3:PutObject", putObject().put("ServerSideEncryption", "aws:kms")),
                equalTo(Optional.empty()));
    }

    /**
     * An object's creation sent as JSON with an Object Lock retention needs {@code s3:PutObjectRetention}, checked with
     * the {@code s3:object-lock-mode} its {@code ObjectLockMode} sets, as a direct creation's
     * {@code x-amz-object-lock-mode} header is: a deny on GOVERNANCE holds for a PutObject and a CreateMultipartUpload
     * setting it, and not for one setting COMPLIANCE.
     */
    @Test
    void aDenyOnTheRetentionModeOfAnObjectsCreationHoldsForOneSentAsJson() {
        RoleResourceAccessAuthorizer reading = readingRequestKeys(denying("s3:PutObjectRetention",
                "s3:object-lock-mode", "GOVERNANCE"));
        ObjectNode governed = putObject().put("ObjectLockMode", "GOVERNANCE")
                .put("ObjectLockRetainUntilDate", "2099-01-01T00:00:00Z");

        String refusal = s3Refusal(reading, "s3:PutObject", governed).orElseThrow();
        assertThat(refusal, containsString("s3:PutObjectRetention"));
        assertThat(refusal, containsString("with an explicit deny"));
        assertThat(s3Refusal(reading, "s3:CreateMultipartUpload", governed).orElseThrow(),
                containsString("s3:PutObjectRetention"));
        assertThat(s3Refusal(reading, "s3:PutObject", governed.deepCopy().put("ObjectLockMode", "COMPLIANCE")),
                equalTo(Optional.empty()));
    }

    /**
     * A PutObjectRetention sent as JSON is checked with the {@code s3:object-lock-mode} its {@code Retention.Mode}
     * sets, as a direct one's {@code <Retention>} body is: a deny on GOVERNANCE holds for it, and not for COMPLIANCE.
     */
    @Test
    void aDenyOnTheModeOfARetentionHoldsForOneSentAsJson() {
        RoleResourceAccessAuthorizer reading = readingRequestKeys(denying("s3:PutObjectRetention",
                "s3:object-lock-mode", "GOVERNANCE"));
        ObjectNode retention = putObject();
        retention.putObject("Retention").put("Mode", "GOVERNANCE").put("RetainUntilDate", "2099-01-01T00:00:00Z");

        String refusal = s3Refusal(reading, "s3:PutObjectRetention", retention).orElseThrow();
        assertThat(refusal, containsString("s3:PutObjectRetention"));
        assertThat(refusal, containsString("with an explicit deny"));
        ObjectNode compliance = retention.deepCopy();
        ((ObjectNode) compliance.get("Retention")).put("Mode", "COMPLIANCE");
        assertThat(s3Refusal(reading, "s3:PutObjectRetention", compliance), equalTo(Optional.empty()));
    }

    /**
     * A PutObjectLegalHold sent as JSON is checked with the {@code s3:object-lock-legal-hold} its
     * {@code LegalHold.Status} sets, as a direct one's {@code <LegalHold>} body is: a deny on ON holds for it, and not
     * for OFF.
     */
    @Test
    void aDenyOnTheStatusOfALegalHoldHoldsForOneSentAsJson() {
        RoleResourceAccessAuthorizer reading = readingRequestKeys(denying("s3:PutObjectLegalHold",
                "s3:object-lock-legal-hold", "ON"));
        ObjectNode on = putObject();
        on.putObject("LegalHold").put("Status", "ON");
        ObjectNode off = putObject();
        off.putObject("LegalHold").put("Status", "OFF");

        assertThat(s3Refusal(reading, "s3:PutObjectLegalHold", on).orElseThrow(),
                containsString("s3:PutObjectLegalHold"));
        assertThat(s3Refusal(reading, "s3:PutObjectLegalHold", off), equalTo(Optional.empty()));
    }

    /**
     * An authorizer reading the condition keys of a request from the generated tables, as the filter reads them, for a
     * role whose policies allow every S3 action and add {@code deny}.
     */
    @SuppressWarnings("unchecked")
    private RoleResourceAccessAuthorizer readingRequestKeys(String deny) {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""", deny)));
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        IamConditionContextResolver reading = new IamConditionContextResolver(none(), none(), none(), none(), none(),
                none(), none(), none(), new RequestContext(), new RegionResolver("us-east-1", ACCOUNT),
                mock(EmulatorConfig.class), null, mock(ResolvedServiceCatalog.class));
        return new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, new ResourceArnBuilder(), reading, new PassedRoleLookups(iamService, List.of()));
    }

    /** A policy denying {@code action} where the request's {@code key} is {@code value}. */
    private static String denying(String action, String key, String value) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"%s","Resource":"*",
                  "Condition":{"StringEquals":{"%s":"%s"}}}]}""".formatted(action, key, value);
    }

    /** The SDK's input of an object's creation, as JSON. */
    private static ObjectNode putObject() {
        return JacksonConfig.jsonMapper().createObjectNode().put("Bucket", "orders").put("Key", "2026/report.csv");
    }

    private Optional<String> s3Refusal(RoleResourceAccessAuthorizer reading, String operation, ObjectNode request) {
        return reading.requestRefusal(ROLE, operation, SentRequest.json(request), "aws", "us-east-1", ACCOUNT);
    }

    /** No bean of its type. */
    @SuppressWarnings("unchecked")
    private static <T> Instance<T> none() {
        Instance<T> instance = mock(Instance.class);
        when(instance.isUnsatisfied()).thenReturn(true);
        when(instance.iterator()).thenAnswer(call -> List.<T>of().iterator());
        return instance;
    }
}
