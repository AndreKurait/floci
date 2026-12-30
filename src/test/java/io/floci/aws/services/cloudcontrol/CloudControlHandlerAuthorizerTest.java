package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.HandlerPrincipal;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.Refusal;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.CloudFormationServiceRole;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import io.floci.aws.services.iam.ScpProvider;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The resources each handler's call is decided on, for what a resource's properties name them by. */
class CloudControlHandlerAuthorizerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";
    private static final String EC2 = "arn:aws:ec2:us-east-1:111111111111:";
    /** What the create's name generator gives, a name none of the resources has. */
    private static final String UNNAMED = "Unnamed";

    private IamEnforcementFilter enforcement;
    private CloudControlHandlerAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        authorizer = new CloudControlHandlerAuthorizer(enforcement, mock(CloudFormationServiceRole.class),
                new RoleResourceAccessAuthorizer(mock(IamService.class),
                        new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                        (Instance<ResourcePolicyProvider>) mock(Instance.class),
                        (Instance<ScpProvider>) mock(Instance.class), new ResourceArnBuilder(), conditionContext),
                mock(CfnResourceDispatcher.class));
    }

    /** Records each check it is asked for, and refuses one on {@code denied}. */
    private static final class Recording implements HandlerPrincipal {

        private final TreeSet<String> asked = new TreeSet<>();
        private final String denied;

        private Recording(String denied) {
            this.denied = denied;
        }

        @Override
        public Optional<String> refusal(String action, String resource, Map<String, List<String>> keys) {
            asked.add(action + " " + resource.replace(EC2, ""));
            return resource.equals(denied) ? Optional.of(action + " refused on " + resource) : Optional.empty();
        }

        @Override
        public HeldDecision held() {
            return held -> Optional.empty();
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
            "AWS::SNS::Topic; arn:aws:sns:us-east-1:111111111111:mine; "
                    + "{'TopicArn': 'arn:aws:sns:us-east-1:111111111111:other'}; "
                    + "sns:DeleteTopic arn:aws:sns:us-east-1:111111111111:mine",
            "AWS::AppConfig::Environment; mine; {'ApplicationId': 'app', 'EnvironmentId': 'other'}; "
                    + "appconfig:DeleteEnvironment arn:aws:appconfig:us-east-1:111111111111:application/app"
                    + "/environment/mine",
            "AWS::EC2::TransitGatewayVpcAttachment; tgw-attach-1; {'Id': 'tgw-attach-other'}; "
                    + "ec2:DeleteTransitGatewayVpcAttachment transit-gateway-attachment/tgw-attach-1",
            "AWS::Logs::LogStream; mine; {'LogGroupName': 'group'}; "
                    + "logs:DeleteLogStream arn:aws:logs:us-east-1:111111111111:log-group:group:log-stream:mine"})
    void anIdTheServiceAssignsIsTheResourcesOwnWhateverItsTemplateSays(String type, String id, String properties,
                                                                      String check) {
        Recording principal = new Recording(null);

        assertEquals(Optional.empty(), authorizer.refusal(type, Handler.DELETE, id, json(properties), principal, REGION,
                ACCOUNT));

        assertTrue(principal.asked.contains(check), principal.asked::toString);
        assertTrue(principal.asked.stream().noneMatch(asked -> asked.contains("other")), principal.asked::toString);
    }

    @Test
    void anUpdateOfTheTagsIsDecidedOnTheResourcesOwnIdToo() {
        Recording principal = new Recording(null);
        JsonNode before = json("{'TopicArn': 'arn:aws:sns:us-east-1:111111111111:other'}");
        JsonNode after = json("{'TopicArn': 'arn:aws:sns:us-east-1:111111111111:other', "
                + "'Tags': [{'Key': 'stage', 'Value': 'dev'}]}");

        assertEquals(Optional.empty(), authorizer.taggingRefusal("AWS::SNS::Topic",
                "arn:aws:sns:us-east-1:111111111111:mine", after, before, after, principal, REGION, ACCOUNT));

        assertEquals(Set.of("sns:TagResource arn:aws:sns:us-east-1:111111111111:mine"), principal.asked);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "{'VolumeId': 'vol-1', 'InstanceId': 'i-1'}   | instance/i-1 volume/vol-1",
            "{'InstanceId': 'i-1'}                        | instance/i-1 volume/Unnamed",
            "{'VolumeId': '', 'InstanceId': 'i-1'}        | instance/i-1 volume/Unnamed",
            "{'VolumeId': null, 'InstanceId': 'i-1'}      | instance/i-1 volume/Unnamed",
            "{'VolumeId': ['vol-1'], 'InstanceId': 'i-1'} | instance/i-1 volume/Unnamed",
            "{'VolumeId': 'vol-1', 'InstanceId': {}}      | instance/Unnamed volume/vol-1",
            "{}                                           | instance/Unnamed volume/Unnamed"})
    void anAttachedVolumeIsDecidedOnTheVolumeAndTheInstance(String properties, String resources) {
        assertCreateAsked("AWS::EC2::VolumeAttachment", properties, "ec2:AttachVolume", resources);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "{'VolumeId': 'vol-1'}   | arn:aws:ec2:us-east-1::snapshot/* volume/vol-1",
            "{}                      | arn:aws:ec2:us-east-1::snapshot/* volume/Unnamed",
            "{'VolumeId': ' '}       | arn:aws:ec2:us-east-1::snapshot/* volume/Unnamed",
            "{'VolumeId': ['vol-1']} | arn:aws:ec2:us-east-1::snapshot/* volume/Unnamed"})
    void aSnapshotIsDecidedOnItsVolumeToo(String properties, String resources) {
        assertCreateAsked("AWS::EC2::Snapshot", properties, "ec2:CreateSnapshot", resources);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "'SubnetIds': ['subnet-1', 'subnet-2']   | subnet/subnet-1 subnet/subnet-2",
            "'SubnetIds': 'subnet-1, subnet-2'       | subnet/subnet-1 subnet/subnet-2",
            "'SubnetIds': ['subnet-1,subnet-2']      | subnet/subnet-1 subnet/subnet-2",
            "'SubnetIds': [['subnet-1', 'subnet-2']] | subnet/subnet-1 subnet/subnet-2",
            "'SubnetIds': ['subnet-1', '']           | subnet/Unnamed subnet/subnet-1",
            "'SubnetIds': ['subnet-1', {}]           | subnet/Unnamed subnet/subnet-1",
            "'SubnetIds': ['subnet-1', null]         | subnet/subnet-1",
            "'SubnetIds': []                         | subnet/Unnamed",
            "'SubnetIds': ''                         | subnet/Unnamed",
            "'SubnetIds': {}                         | subnet/Unnamed",
            "'SubnetIds': null                       | subnet/Unnamed",
            "'Other': 'subnet-1'                     | subnet/Unnamed"})
    void aCreateIsDecidedOnEachResourceItsListNames(String subnets, String resources) {
        for (String type : List.of("AWS::EC2::TransitGatewayAttachment", "AWS::EC2::TransitGatewayVpcAttachment")) {
            assertCreateAsked(type, "{'TransitGatewayId': 'tgw-1', 'VpcId': 'vpc-1', " + subnets + "}",
                    "ec2:CreateTransitGatewayVpcAttachment", resources + " transit-gateway-attachment/*"
                            + " transit-gateway/tgw-1 vpc/vpc-1");
        }
    }

    @Test
    void aCreateIsDecidedOnWhatAPropertyAddsToItsListToo() {
        assertCreateAsked("AWS::EC2::TransitGatewayVpcAttachment",
                "{'TransitGatewayId': 'tgw-1', 'VpcId': 'vpc-1', 'SubnetIds': ['subnet-1'], "
                        + "'AddSubnetIds': ['subnet-2']}", "ec2:CreateTransitGatewayVpcAttachment",
                "subnet/subnet-1 subnet/subnet-2 transit-gateway-attachment/* transit-gateway/tgw-1 vpc/vpc-1");
    }

    @Test
    void oneResourceOfAListThatIsRefusedRefusesTheCreate() {
        Recording principal = new Recording(EC2 + "subnet/subnet-2");

        Optional<Refusal> refused = authorizer.createRefusal("AWS::EC2::TransitGatewayAttachment",
                json("{'TransitGatewayId': 'tgw-1', 'VpcId': 'vpc-1', 'SubnetIds': ['subnet-1', 'subnet-2']}"),
                principal, REGION, ACCOUNT, () -> UNNAMED);

        assertEquals("ec2:CreateTransitGatewayVpcAttachment refused on " + EC2 + "subnet/subnet-2",
                refused.orElseThrow().message());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "'SubnetIds': ['a', 'b'] | 'SubnetIds': ['b', 'a'] | -",
            "'SubnetIds': ['a']      | 'SubnetIds': ['a', 'b'] | subnet/b",
            "'SubnetIds': ['a', 'b'] | 'SubnetIds': 'b,c,d'    | subnet/a subnet/c subnet/d",
            "'SubnetIds': ['a']      | 'SubnetIds': ['a', '']  | subnet/tgw-attach-1",
            "'SubnetIds': ['a']      | 'SubnetIds': ['a', {}]  | subnet/tgw-attach-1",
            "'SubnetIds': ['a']      | 'Other': 'b'            | subnet/a",
            "                        | 'SubnetIds': ['a', 'b'] | subnet/a subnet/b"})
    void anUpdateIsDecidedOnEachResourceItAddsToOrRemovesFromAList(String before, String after, String resources) {
        assertUpdateAsked("AWS::EC2::TransitGatewayAttachment", before, after, resources);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "'Other': 'a'                                 | 'AddSubnetIds': ['b'], 'RemoveSubnetIds': ['a'] | "
                    + "subnet/a subnet/b",
            "'AddSubnetIds': ['b'], 'RemoveSubnetIds': [] | 'AddSubnetIds': ['b', 'c']                      | "
                    + "subnet/c",
            "'AddSubnetIds': ['b']                        | 'Other': 'a'                                    | -"})
    void anUpdateIsDecidedOnWhatItsPropertiesAddAndRemove(String before, String after, String resources) {
        assertUpdateAsked("AWS::EC2::TransitGatewayVpcAttachment", before, after, resources);
    }

    @ParameterizedTest
    @CsvSource({
            "AWS::EC2::VolumeAttachment, vol-1|i-1, ec2:DetachVolume instance/i-1, ec2:DetachVolume volume/vol-1",
            "AWS::EC2::TransitGatewayAttachment, tgw-attach-1, "
                    + "ec2:DeleteTransitGatewayVpcAttachment transit-gateway-attachment/tgw-attach-1,",
            "AWS::EC2::Snapshot, arn:aws:ec2:us-east-1::snapshot/snap-1, "
                    + "ec2:DeleteSnapshot arn:aws:ec2:us-east-1::snapshot/snap-1,",
            "AWS::EC2::Snapshot, arn:aws:ec2:us-east-1:111111111111:snapshot/snap-1, "
                    + "ec2:DeleteSnapshot arn:aws:ec2:us-east-1::snapshot/snap-1,"})
    void aDeleteIsDecidedOnWhatTheIdentifierNames(String type, String identifier, String first, String second) {
        Recording principal = new Recording(null);

        assertEquals(Optional.empty(), authorizer.refusal(type, Handler.DELETE, identifier, null, principal, REGION,
                ACCOUNT));

        assertEquals(second == null ? List.of(first) : List.of(first, second), List.copyOf(principal.asked));
    }

    @Test
    void anUpdateMadeAsTheRequestsCallerIsDecidedOnWhatItAddsToo() {
        Recording caller = new Recording(null);
        when(enforcement.serviceRequestRefusal(anyString(), anyString(), anyMap())).thenAnswer(call ->
                caller.refusal(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        JsonNode before = json("{'SubnetIds': ['subnet-1']}");

        assertEquals(Optional.empty(), authorizer.updateRefusal("AWS::EC2::TransitGatewayAttachment", "tgw-attach-1",
                before, before, json("{'SubnetIds': ['subnet-1', 'subnet-2']}"), (String) null, REGION, ACCOUNT));

        assertEquals(asked("ec2:ModifyTransitGatewayVpcAttachment",
                "subnet/subnet-2 transit-gateway-attachment/tgw-attach-1"), caller.asked);
    }

    /** As where a stack rolls back to a deployment that is not on record. */
    @Test
    void anUpdateOfWhichNoPropertiesAreKnownIsDecidedOnTheResourceAlone() {
        Recording principal = new Recording(null);

        assertEquals(Optional.empty(), authorizer.updateRefusal("AWS::EC2::TransitGatewayAttachment", "tgw-attach-1",
                null, null, null, principal, REGION, ACCOUNT));

        assertEquals(Set.of("ec2:ModifyTransitGatewayVpcAttachment transit-gateway-attachment/tgw-attach-1"),
                principal.asked);
    }

    @Test
    void aNameTheSchemaRequiresIsNotOneTheHandlerGenerates() {
        assertTrue(CloudControlHandlerAuthorizer.leavesNameOut("AWS::SQS::Queue", json("{}")));
        assertTrue(CloudControlHandlerAuthorizer.leavesNameOut("AWS::Logs::LogStream", json("{'LogGroupName': 'g'}")));
        assertFalse(CloudControlHandlerAuthorizer.leavesNameOut("AWS::Logs::LogStream",
                json("{'LogStreamName': 's'}")));
        assertFalse(CloudControlHandlerAuthorizer.leavesNameOut("AWS::EC2::VolumeAttachment", json("{}")));
        assertFalse(CloudControlHandlerAuthorizer.leavesNameOut("AWS::EC2::TransitGatewayAttachment",
                json("{'TransitGatewayId': 'tgw-1', 'VpcId': 'vpc-1', 'SubnetIds': ['subnet-1']}")));
    }

    private void assertCreateAsked(String type, String properties, String call, String resources) {
        Recording principal = new Recording(null);

        assertEquals(Optional.empty(), authorizer.createRefusal(type, json(properties), principal, REGION, ACCOUNT,
                () -> UNNAMED));

        assertEquals(asked(call, resources), principal.asked);
    }

    private void assertUpdateAsked(String type, String before, String after, String resources) {
        Recording principal = new Recording(null);

        assertEquals(Optional.empty(), authorizer.updateRefusal(type, "tgw-attach-1", null,
                before == null ? null : json("{" + before + "}"), json("{" + after + "}"), principal, REGION, ACCOUNT));

        TreeSet<String> asked = asked("ec2:ModifyTransitGatewayVpcAttachment",
                resources + " transit-gateway-attachment/tgw-attach-1");
        asked.remove("ec2:ModifyTransitGatewayVpcAttachment -");
        assertEquals(asked, principal.asked);
    }

    private static TreeSet<String> asked(String call, String resources) {
        TreeSet<String> asked = new TreeSet<>();
        for (String resource : resources.split(" ")) {
            asked.add(call + " " + resource);
        }
        return asked;
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text.replace('\'', '"'));
    }
}
