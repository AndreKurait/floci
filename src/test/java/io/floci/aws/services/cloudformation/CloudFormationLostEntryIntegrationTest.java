package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An entry of a list that the resource lost, or got, without its stack: outside it, or in an update whose rollback was
 * skipped. The templates of an update do not tell of it, and the update moves it only for who may.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationLostEntryIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String NETWORK = """
            ,'Vpc':{'Type':'AWS::EC2::VPC','Properties':{'CidrBlock':'10.0.0.0/16'}},
            'A':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.1.0/24',
              'AvailabilityZone':'us-east-1a'}},
            'B':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.2.0/24',
              'AvailabilityZone':'us-east-1b'}},
            'C':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.3.0/24',
              'AvailabilityZone':'us-east-1c'}}""";
    private static final String FIREWALL = "'FirewallName':'wall','VpcId':{'Ref':'Vpc'},'FirewallPolicyArn':"
            + "{'Ref':'Policy'},'SubnetChangeProtection':false,'AvailabilityZoneChangeProtection':false,";
    private static final String POLICY = NETWORK + """
            ,'Policy':{'Type':'AWS::NetworkFirewall::FirewallPolicy','Properties':{'FirewallPolicyName':'policy',
              'FirewallPolicy':{'StatelessDefaultActions':['aws:pass'],
                'StatelessFragmentDefaultActions':['aws:pass']}}}""";
    private static final String BALANCER = """
            {'Type':'AWS::ElasticLoadBalancing::LoadBalancer','Properties':{'AvailabilityZones':['us-east-1a'],
              'Listeners':[{'Protocol':'HTTP','LoadBalancerPort':'80','InstancePort':'8080'}]}}""";
    private static final String TARGET_GROUP = """
            {'Type':'AWS::ElasticLoadBalancingV2::TargetGroup','Properties':{'Protocol':'HTTP','Port':80,
              'VpcId':{'Ref':'Vpc'}}}""";
    private static final String DATABASE = """
            {'Type':'AWS::RDS::DBInstance','Properties':{'Engine':'postgres','AllocatedStorage':'20',
              'DBInstanceClass':'db.t3.micro','MasterUsername':'admin_user','MasterUserPassword':'correct-horse-1'}}""";
    private static final String ROLE = "{'Fn::Sub':'arn:aws:iam::${AWS::AccountId}:role/passed'}";
    private static final String LISTENER = "{'Protocol':'TCP','LoadBalancerPort':'%1$s','InstancePort':'%1$s'}";
    /** A deregistered target of the group is not listed as draining. */
    private static final String LEAVES_AT_ONCE = "'TargetGroupAttributes':"
            + "[{'Key':'deregistration_delay.timeout_seconds','Value':'0'}],";
    private static final String ALL = statement("Allow", "*", "*");

    @Inject
    CloudFormationService stacks;

    @ParameterizedTest(name = "{0}")
    @MethodSource("lists")
    void anEntryTheResourceLostIsGivenOnlyByWhoMayGiveIt(Entries list) {
        deploy("CreateStack", root, list.template(list.two), "CREATE_COMPLETE");
        deployedFrom(list.template(list.one + "," + list.two));

        refused(list.template(list.one), list.gives);
        assertThat(read(list), not(containsString(entry(list))));

        deploy("UpdateStack", root, list.template(list.one), "UPDATE_COMPLETE");
        assertThat(read(list), containsString(entry(list)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("takenLists")
    void anEntryTheResourceGotIsTakenOnlyByWhoMayTakeIt(Entries list) {
        deploy("CreateStack", root, list.template(list.one), "CREATE_COMPLETE");
        deployedFrom(list.template(""));

        refused(list.template(list.two), list.takes);
        assertThat(read(list), containsString(entry(list)));

        deploy("UpdateStack", root, list.template(list.two), "UPDATE_COMPLETE");
        assertThat(read(list), not(containsString(entry(list))));
    }

    /** What the resource has as the template says needs no right to be given. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("pairs")
    void anEntryTheResourceHasIsNotAskedForWhenAnotherOneIsDropped(Entries list) {
        deploy("CreateStack", root, list.template(list.one + "," + list.two), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(ALL, statement("Deny", list.gives, "*")), list.template(list.one),
                "UPDATE_COMPLETE");
        assertThat(read(list), containsString(entry(list)));
    }

    /** The lists that take two entries: a repository has one external connection at most, and a DB proxy one target. */
    static Stream<Entries> pairs() {
        return lists().filter(list -> !Set.of("ExternalConnections", "DBInstanceIdentifiers").contains(list.property));
    }

    @Test
    void theSecondAddressOfAnEndpointInOneSubnetIsAskedForToo() {
        Entries addresses = lists().filter(list -> "IpAddresses".equals(list.property)).findFirst().orElseThrow();
        String twice = addresses.one + "," + addresses.one;
        deploy("CreateStack", root, addresses.template(addresses.one + "," + addresses.two), "CREATE_COMPLETE");
        deployedFrom(addresses.template(twice + "," + addresses.two));

        refused(addresses.template(twice), addresses.gives);

        deploy("UpdateStack", root, addresses.template(twice), "UPDATE_COMPLETE");
        assertEquals(3, read(addresses).split(entry(addresses), -1).length);
    }

    /** What the rollback puts back is the target the rule had, and its caller may not send to that one. */
    @Test
    void aTargetChangedOutsideTheStackIsPutBackOnlyByWhoMayNameIt() {
        String outside = "arn:aws:sqs:us-east-1:111111111111:outside";
        String target = "{'Id':'one','Arn':'arn:aws:sqs:us-east-1:111111111111:%s'}";
        deploy("CreateStack", root, rule(target.formatted("first")), "CREATE_COMPLETE");
        events("PutTargets", "{'Rule':'rule','Targets':[" + target.formatted("outside") + "]}");

        assertUndoRefused(caller(STACKS_ONLY, allow("events:*"), "{\"Effect\":\"Deny\",\"Resource\":\"*\","
                        + "\"Action\":\"events:PutTargets\",\"Condition\":{\"ForAnyValue:StringEquals\":"
                        + "{\"events:TargetArn\":\"" + outside + "\"}}}"),
                rule(target.formatted("second")), "events:PutTargets");
        assertThat(events("ListTargetsByRule", "{'Rule':'rule'}"), containsString(":second"));

        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(events("ListTargetsByRule", "{'Rule':'rule'}"), containsString(outside));
    }

    /** PutTargets keeps the role of an event bus of another account where a request names none. */
    @Test
    void theRoleThatATargetKeepsIsNoChangeOfIt() {
        String bus = "'Id':'bus','Arn':'arn:aws:events:us-east-1:222222222222:event-bus/other'";
        String queue = ",{'Id':'queue','Arn':'arn:aws:sqs:us-east-1:111111111111:first'}";
        deploy("CreateStack", root, rule("{" + bus + ",'RoleArn':" + ROLE + "}" + queue), "CREATE_COMPLETE");
        deploy("UpdateStack", root, rule("{" + bus + "}" + queue), "UPDATE_COMPLETE");

        deploy("UpdateStack", caller(ALL, statement("Deny", "events:PutTargets", "*")), rule("{" + bus + "}"),
                "UPDATE_COMPLETE");
        assertThat(events("ListTargetsByRule", "{'Rule':'rule'}"),
                allOf(containsString(":role/passed"), not(containsString("queue"))));
    }

    private static String rule(String targets) {
        return resource("AWS::Events::Rule", "\"Name\":\"rule\",\"EventPattern\":{\"source\":[\"a\"]},\"Targets\":["
                + targets.replace('\'', '"') + "]");
    }

    private String events(String action, String body) {
        return given().port(port()).header("Authorization", auth(account, "events"))
                .contentType("application/x-amz-json-1.1").header("X-Amz-Target", "AWSEvents." + action)
                .body(body.replace('\'', '"')).post("/").then().statusCode(200).extract().asString();
    }

    static Stream<Entries> takenLists() {
        return lists().filter(list -> list.takes != null);
    }

    static Stream<Entries> lists() {
        String subnet = "{'SubnetId':{'Ref':'%s'}}";
        String zone = "{'AvailabilityZone':'us-east-1%s'}";
        String queue = "{'Id':'%1$s','Arn':'arn:aws:sqs:us-east-1:111111111111:%1$s'}";
        String hook = "{'LifecycleHookName':'%s','LifecycleTransition':'autoscaling:EC2_INSTANCE_LAUNCHING'}";
        String role = "{'RoleArn':{'Fn::Sub':'arn:aws:iam::${AWS::AccountId}:role/%s'}%s}";
        String imports = role.formatted("first", ",'FeatureName':'s3Import'");
        String exports = role.formatted("second", ",'FeatureName':'s3Export'");
        String login = "'MasterUsername':'admin_user','MasterUserPassword':'correct-horse-1',";
        return Stream.of(
                new Entries("AWS::Transfer::User", "SshPublicKeys", "'ssh-rsa AAAAfirst'", "'ssh-rsa AAAAsecond'",
                        "transfer:ImportSshPublicKey", null)
                        .having("'UserName':'user','ServerId':{'Fn::GetAtt':['Server','ServerId']},'Role':" + ROLE
                                + ",",
                                ",'Server':{'Type':'AWS::Transfer::Server'}")
                        .read("AAAAfirst", "{'Fn::GetAtt':['Server','ServerId']}", "transfer",
                                "TransferService.DescribeUser", "{'ServerId':'{Id}','UserName':'user'}"),
                new Entries("AWS::ElasticLoadBalancingV2::TargetGroup", "Targets", "{'Id':'10.0.1.11'}",
                        "{'Id':'10.0.1.12'}", "elasticloadbalancing:RegisterTargets",
                        "elasticloadbalancing:DeregisterTargets")
                        .having("'Protocol':'HTTP','Port':80,'TargetType':'ip','VpcId':{'Ref':'Vpc'}," + LEAVES_AT_ONCE,
                                NETWORK)
                        .read("10.0.1.11", null, "elasticloadbalancing", "DescribeTargetHealth", "TargetGroupArn",
                                "{Id}"),
                new Entries("AWS::Events::Rule", "Targets", queue.formatted("first"), queue.formatted("second"),
                        "events:PutTargets", "events:RemoveTargets")
                        .having("'Name':'rule','EventPattern':{'source':['a']},", "")
                        .read(":first", null, "events", "AWSEvents.ListTargetsByRule", "{'Rule':'rule'}"),
                new Entries("AWS::NetworkFirewall::Firewall", "SubnetMappings", subnet.formatted("A"),
                        subnet.formatted("B"), "network-firewall:AssociateSubnets",
                        "network-firewall:DisassociateSubnets")
                        .having(FIREWALL, POLICY)
                        .read("{'Ref':'A'}", null, "network-firewall", "NetworkFirewall_20201112.DescribeFirewall",
                                "{'FirewallName':'wall'}"),
                new Entries("AWS::NetworkFirewall::Firewall", "AvailabilityZoneMappings", zone.formatted("a"),
                        zone.formatted("b"), "network-firewall:AssociateAvailabilityZones",
                        "network-firewall:DisassociateAvailabilityZones")
                        .having(FIREWALL + "'SubnetMappings':[{'SubnetId':{'Ref':'C'}}],", POLICY)
                        .read("\"AvailabilityZone\":\"us-east-1a\"", null, "network-firewall",
                                "NetworkFirewall_20201112.DescribeFirewall",
                                "{'FirewallName':'wall'}"),
                new Entries("AWS::CodeArtifact::Repository", "ExternalConnections", "'public:npmjs'", "'public:pypi'",
                        "codeartifact:AssociateExternalConnection", "codeartifact:DisassociateExternalConnection")
                        .having("'RepositoryName':'repository','DomainName':{'Fn::GetAtt':['Domain','Name']},",
                                ",'Domain':{'Type':'AWS::CodeArtifact::Domain','Properties':{'DomainName':'domain'}}")
                        .read("public:npmjs", null, "codeartifact", "/v1/repository?domain=domain&repository="
                                + "repository"),
                new Entries("AWS::Route53Resolver::ResolverEndpoint", "IpAddresses", subnet.formatted("A"),
                        subnet.formatted("B"), "route53resolver:AssociateResolverEndpointIpAddress",
                        "route53resolver:DisassociateResolverEndpointIpAddress")
                        .having("'Direction':'OUTBOUND','SecurityGroupIds':[{'Fn::GetAtt':['Vpc',"
                                + "'DefaultSecurityGroup']}],", NETWORK)
                        .beside(subnet.formatted("C"))
                        .read("{'Ref':'A'}", null, "route53resolver",
                                "Route53Resolver.ListResolverEndpointIpAddresses", "{'ResolverEndpointId':'{Id}'}"),
                group("TargetGroupARNs", "{'Ref':'First'}", "{'Ref':'Second'}",
                        "autoscaling:AttachLoadBalancerTargetGroups", NETWORK + pair(TARGET_GROUP))
                        .read("{'Ref':'First'}", null, "autoscaling", "DescribeAutoScalingGroups"),
                group("LoadBalancerNames", "{'Ref':'First'}", "{'Ref':'Second'}", "autoscaling:AttachLoadBalancers",
                        pair(BALANCER))
                        .read("{'Ref':'First'}", null, "autoscaling", "DescribeAutoScalingGroups"),
                group("TrafficSources", "{'Type':'elbv2','Identifier':{'Ref':'First'}}",
                        "{'Type':'elbv2','Identifier':{'Ref':'Second'}}", "autoscaling:AttachTrafficSources",
                        NETWORK + pair(TARGET_GROUP))
                        .read("{'Ref':'First'}", null, "autoscaling", "DescribeTrafficSources",
                                "AutoScalingGroupName", "group"),
                group("LifecycleHookSpecificationList", hook.formatted("first"), hook.formatted("second"),
                        "autoscaling:PutLifecycleHook", "")
                        .read("first", null, "autoscaling", "DescribeLifecycleHooks", "AutoScalingGroupName",
                                "group"),
                balancer("Instances", "'i-0000000000000000a'", "'i-0000000000000000b'",
                        "RegisterInstancesWithLoadBalancer", "DeregisterInstancesFromLoadBalancer")
                        .having("'AvailabilityZones':['us-east-1a'],'Listeners':[" + LISTENER.formatted("80")
                                + "],", "")
                        .read("i-0000000000000000a", null, "elasticloadbalancing", "DescribeLoadBalancers",
                                "Version", "2012-06-01"),
                balancer("AvailabilityZones", "'us-east-1a'", "'us-east-1b'",
                        "EnableAvailabilityZonesForLoadBalancer", "DisableAvailabilityZonesForLoadBalancer")
                        .having("'Listeners':[" + LISTENER.formatted("80") + "],", "")
                        .beside("'us-east-1c'")
                        .read("us-east-1a", null, "elasticloadbalancing", "DescribeLoadBalancers", "Version",
                                "2012-06-01"),
                balancer("Listeners", LISTENER.formatted("81"), LISTENER.formatted("82"),
                        "CreateLoadBalancerListeners", "DeleteLoadBalancerListeners")
                        .having("'AvailabilityZones':['us-east-1a'],", "")
                        .read("<LoadBalancerPort>81</LoadBalancerPort>", null, "elasticloadbalancing",
                                "DescribeLoadBalancers", "Version", "2012-06-01"),
                new Entries("AWS::SecretsManager::Secret", "ReplicaRegions", "{'Region':'eu-west-1'}",
                        "{'Region':'us-west-2'}", "secretsmanager:ReplicateSecretToRegions", null)
                        .having("'Name':'secret','SecretString':'value',", "")
                        .read("eu-west-1", null, "secretsmanager", "secretsmanager.DescribeSecret",
                                "{'SecretId':'secret'}"),
                new Entries("AWS::RDS::DBProxyTargetGroup", "DBInstanceIdentifiers", "{'Ref':'First'}",
                        "{'Ref':'Second'}", "rds:RegisterDBProxyTargets", "rds:DeregisterDBProxyTargets")
                        .having("'DBProxyName':{'Ref':'Proxy'},'TargetGroupName':'default',", NETWORK + pair(DATABASE)
                                + ",'Proxy':{'Type':'AWS::RDS::DBProxy','Properties':{'DBProxyName':'proxy',"
                                + "'EngineFamily':'POSTGRESQL','DefaultAuthScheme':'IAM_AUTH',"
                                + "'RoleArn':" + ROLE + ","
                                + "'VpcSubnetIds':[{'Ref':'A'},{'Ref':'B'}]}}")
                        .read("{'Ref':'First'}", null, "rds", "DescribeDBProxyTargets", "DBProxyName", "proxy"),
                new Entries("AWS::RDS::DBCluster", "AssociatedRoles", imports, exports, "rds:AddRoleToDBCluster", null)
                        .having("'Engine':'aurora-postgresql'," + login, "")
                        .read(":role/first", null, "rds", "DescribeDBClusters", "DBClusterIdentifier", "{Id}"),
                new Entries("AWS::RDS::DBInstance", "AssociatedRoles", imports, exports, "rds:AddRoleToDBInstance",
                        null)
                        .having("'Engine':'postgres','AllocatedStorage':'20','DBInstanceClass':'db.t3.micro'," + login,
                                "")
                        .read(":role/first", null, "rds", "DescribeDBInstances", "DBInstanceIdentifier", "{Id}"),
                new Entries("AWS::Neptune::DBCluster", "AssociatedRoles", role.formatted("first", ""),
                        role.formatted("second", ""), "rds:AddRoleToDBCluster", "rds:RemoveRoleFromDBCluster")
                        .having("'BackupRetentionPeriod':7,", "")
                        .read(":role/first", null, "rds", "DescribeDBClusters", "DBClusterIdentifier", "{Id}"));
    }

    private static Entries group(String property, String one, String two, String gives, String resources) {
        return new Entries("AWS::AutoScaling::AutoScalingGroup", property, one, two, gives, null)
                .having("'AutoScalingGroupName':'group','MinSize':'0','MaxSize':'1','LaunchConfigurationName':"
                        + "{'Ref':'Launch'},'AvailabilityZones':['us-east-1a'],", resources
                        + ",'Launch':{'Type':'AWS::AutoScaling::LaunchConfiguration','Properties':"
                        + "{'ImageId':'ami-12345678','InstanceType':'t3.micro'}}");
    }

    private static Entries balancer(String property, String one, String two, String gives, String takes) {
        return new Entries("AWS::ElasticLoadBalancing::LoadBalancer", property, one, two,
                "elasticloadbalancing:" + gives, "elasticloadbalancing:" + takes);
    }

    private static String pair(String resource) {
        return ",'First':" + resource + ",'Second':" + resource;
    }

    private void deployedFrom(String template) {
        CloudFormationTagUpdateTest.deployedFrom(stacks, template, stack,
                JsonNodeFactory.instance.objectNode().put("account", account));
    }

    /** The update fails as its caller may not do {@code action}, and there is nothing to roll back. */
    private void refused(String template, String action) {
        send("UpdateStack", caller(ALL, statement("Deny", action, "*")), template, null);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    /** What {@code list} has of its first entry in the answer of {@link #read}. */
    private String entry(Entries list) {
        return list.entry.startsWith("{") ? output("Entry") : list.entry;
    }

    private String read(Entries list) {
        String[] request = Arrays.stream(list.request)
                .map(part -> part.replace("{Id}", output("Id")).replace('\'', '"')).toArray(String[]::new);
        Map<String, String> signed = Map.of("Authorization", auth(account, list.service));
        RequestSpecification http = given().port(port()).headers(signed);
        if (request[0].startsWith("/")) {
            return http.get(request[0]).then().statusCode(200).extract().asString();
        }
        if (request[0].contains(".")) {
            String version = "network-firewall".equals(list.service) ? "1.0" : "1.1";
            return http.contentType("application/x-amz-json-" + version).header("X-Amz-Target", request[0])
                    .body(request[1]).post("/").then().statusCode(200).extract().asString();
        }
        return EnforcementFixtures.query(port(), signed.get("Authorization"), request[0],
                Arrays.copyOfRange(request, 1, request.length)).statusCode(200).extract().asString();
    }

    private String output(String name) {
        return CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), name);
    }

    /** The list {@code property} of a resource, two entries of it, and what gives it one or takes one. */
    private static final class Entries {

        private final String type;
        private final String property;
        private final String one;
        private final String two;
        private final String gives;
        private final String takes;
        private String others;
        private String resources;
        private String kept = "";
        private String entry;
        private String id;
        private String service;
        private String[] request;

        /** {@code takes} is null where an update leaves an entry given outside the stack. */
        Entries(String type, String property, String one, String two, String gives, String takes) {
            this.type = type;
            this.property = property;
            this.one = one;
            this.two = two;
            this.gives = gives;
            this.takes = takes;
        }

        Entries having(String others, String resources) {
            this.others = others;
            this.resources = resources;
            return this;
        }

        /** An entry that the list always has beside the others. */
        Entries beside(String kept) {
            this.kept = kept;
            return this;
        }

        /** The answer to {@code request} holds {@code entry} while the resource has the first entry. */
        Entries read(String entry, String id, String service, String... request) {
            this.entry = entry;
            this.id = id == null ? "{'Ref':'Resource'}" : id;
            this.service = service;
            this.request = request;
            return this;
        }

        String template(String entries) {
            String all = kept.isEmpty() || entries.isEmpty() ? kept + entries : kept + "," + entries;
            return ("{'Resources':{'Resource':{'Type':'" + type + "','Properties':{" + others + "'" + property + "':["
                    + all + "]}}" + resources + "},'Outputs':{'Id':{'Value':" + id + "},'Entry':{'Value':"
                    + (entry.startsWith("{") ? entry : "'none'") + "}}}").replace('\'', '"');
        }

        @Override
        public String toString() {
            return type + " " + property;
        }
    }
}
