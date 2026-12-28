package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.KeyAlgorithm;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ReplicaDescription;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Certificate;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack changes a hosted zone, a listener and a table that it did not make only as whoever runs it may change them
 * directly.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRecordAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CHANGE = "route53:ChangeResourceRecordSets";
    private static final String ADD = "elasticloadbalancing:AddListenerCertificates";
    private static final String REMOVE = "elasticloadbalancing:RemoveListenerCertificates";
    private static final String READ_CLIENT = "cognito-idp:DescribeUserPoolClient";

    private final String domain = "zone-" + suffix + ".test";
    private Route53Client route53;
    private String zone;

    @BeforeEach
    void zone() {
        route53 = AwsTestClients.create(Route53Client.builder(), account, Region.US_EAST_1, baseUri);
        zone = route53.createHostedZone(request -> request.name(domain).callerReference(suffix)).hostedZone().id()
                .replace("/hostedzone/", "");
    }

    @AfterEach
    void close() {
        route53.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"RecordSet", "RecordSetGroup"})
    void aRecordIsWrittenMovedAndDeletedOnlyAsTheCallerMay(String kind) {
        String first = record(kind, "first");
        String second = record(kind, "second");
        String arn = "arn:aws:route53:::hostedzone/";
        assertCreateRefused(caller(STACKS_ONLY), first, CHANGE, zone);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", CHANGE, arn + "ZOTHER")), first, CHANGE, zone);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, named("second")), first, CHANGE, zone);
        deleteStack(root);
        assertEquals(Set.of(), records());
        deploy("CreateStack", caller(STACKS_ONLY, named("first")), first, "CREATE_COMPLETE");

        assertUpdateRefused(second, CHANGE, named("first"));
        // The record it leaves is asked for before the one that takes its place is written.
        assertUpdateRefused(second, CHANGE, named("second"));
        assertEquals(Set.of("first." + domain + "."), records());
        deploy("UpdateStack", caller(STACKS_ONLY, named("first", "second")), second, "UPDATE_COMPLETE");
        assertEquals(Set.of("second." + domain + "."), records());

        assertDeleteRefused(CHANGE, named("first"));
        assertEquals(Set.of("second." + domain + "."), records());
        deleteStack(caller(STACKS_ONLY, statement("Allow", CHANGE, arn + zone)));
        assertEquals(Set.of(), records());
    }

    /** A request to Route 53 is made in its own Region whatever Region the stack is in. */
    @Test
    void aRecordIsAskedForInTheRegionOfRoute53() {
        String condition = "{\"Effect\":\"Allow\",\"Action\":\"" + CHANGE + "\",\"Resource\":\"*\",\"Condition\":{"
                + "\"StringEquals\":{\"aws:RequestedRegion\":\"us-east-1\"}}}";
        Map<String, String> west = Map.of("Authorization", caller(STACKS_ONLY, condition).get("Authorization")
                .replace("us-east-1", "eu-west-1"));
        send("CreateStack", west, record("RecordSet", "west"), null);
        try {
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", west.get("Authorization"));
            assertEquals(Set.of("west." + domain + "."), records());
        } finally {
            cfn("DeleteStack", west).when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack, west.get("Authorization"));
        }
    }

    @Test
    void aCertificatesValidationRecordIsWrittenOnlyByWhoMayWriteIt() {
        String request = "acm:RequestCertificate";
        String template = resource("AWS::CertificateManager::Certificate", "\"DomainName\":\"app." + domain
                + "\",\"ValidationMethod\":\"DNS\",\"DomainValidationOptions\":[{\"DomainName\":\"app." + domain
                + "\",\"HostedZoneId\":\"" + zone + "\"}]");
        assertCreateRefused(caller(STACKS_ONLY, allow(request)), template, CHANGE, zone);
        assertEquals(Set.of(), records());
        try (AcmClient acm = AwsTestClients.create(AcmClient.builder(), account, Region.US_EAST_1, baseUri)) {
            assertEquals(List.of(), acm.listCertificates().certificateSummaryList());
        }
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(request, CHANGE)), template, "CREATE_COMPLETE");
        assertEquals(1, records().size());

        String tagged = template.replace("\"ValidationMethod\"", "\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}],"
                + "\"ValidationMethod\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("acm:AddTagsToCertificate")), tagged, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aListenerGetsAndLosesCertificatesOnlyAsTheCallerMay() {
        try (ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), account,
                Region.US_EAST_1, baseUri);
             AcmClient acm = AwsTestClients.create(AcmClient.builder(), account, Region.US_EAST_1, baseUri);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri)) {
            String first = certificate(acm, "first");
            String second = certificate(acm, "second");
            String listener = listener(elb, ec2, certificate(acm, "main"));
            String other = listener.replaceAll("[^/]+$", "0123456789abcdef");
            String one = certificates(listener, first);
            String two = certificates(listener, second);

            assertCreateRefused(caller(STACKS_ONLY), one, ADD, listener);
            deleteStack(root);
            assertCreateRefused(caller(STACKS_ONLY, statement("Allow", ADD, other)), one, ADD, listener);
            deleteStack(root);
            assertEquals(Set.of(), extra(elb, listener));
            deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", ADD, listener)), one, "CREATE_COMPLETE");

            assertUpdateRefused(two, ADD, statement("Allow", REMOVE, listener));
            assertUpdateRefused(two, REMOVE, statement("Allow", ADD, listener));
            assertEquals(Set.of(first), extra(elb, listener));
            deploy("UpdateStack", caller(STACKS_ONLY, allow(ADD, REMOVE)), two, "UPDATE_COMPLETE");
            assertEquals(Set.of(second), extra(elb, listener));

            assertDeleteRefused(REMOVE, statement("Allow", ADD, listener));
            assertEquals(Set.of(second), extra(elb, listener));
            deleteStack(caller(STACKS_ONLY, statement("Allow", REMOVE, listener)));
            assertEquals(Set.of(), extra(elb, listener));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Listener", "ListenerRule"})
    void aSignInWithAUserPoolIsSetUpOnlyByWhoMayReadItsClient(String kind) {
        boolean rule = "ListenerRule".equals(kind);
        String create = "elasticloadbalancing:Create" + (rule ? "Rule" : "Listener");
        String modify = "elasticloadbalancing:Modify" + (rule ? "Rule" : "Listener");
        try (ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), account,
                Region.US_EAST_1, baseUri);
             AcmClient acm = AwsTestClients.create(AcmClient.builder(), account, Region.US_EAST_1, baseUri);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri)) {
            String certificate = certificate(acm, "main");
            String listener = listener(elb, ec2, certificate);
            String on = rule ? listener : elb.describeListeners(request -> request.listenerArns(listener)).listeners()
                    .getFirst().loadBalancerArn();

            assertCreateRefused(caller(STACKS_ONLY, allow(create), readsClientOf("two")),
                    signIn(kind, on, certificate, "one", 8443), READ_CLIENT, pool("one"));
            assertEquals(1, rule ? elb.describeRules(request -> request.listenerArn(on)).rules().size()
                    : elb.describeListeners(request -> request.loadBalancerArn(on)).listeners().size());
            deleteStack(root);
            deploy("CreateStack", caller(STACKS_ONLY, allow(create), readsClientOf("one")),
                    signIn(kind, on, certificate, "one", 8443), "CREATE_COMPLETE");

            assertUpdateRefused(signIn(kind, on, certificate, "two", 8443), READ_CLIENT, allow(modify),
                    readsClientOf("one"));
            deploy("UpdateStack", caller(STACKS_ONLY, allow(modify, "elasticloadbalancing:SetRulePriorities")),
                    signIn(kind, on, certificate, "one", 8444), "UPDATE_COMPLETE");
            deploy("UpdateStack", caller(STACKS_ONLY, allow(modify), readsClientOf("two")),
                    signIn(kind, on, certificate, "two", 8444), "UPDATE_COMPLETE");
        }
        deleteStack(root);
    }

    @Test
    void aRuleGetsItsFormerSignInBackByWhoMayNotReadItsClient() {
        try (ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), account,
                Region.US_EAST_1, baseUri);
             AcmClient acm = AwsTestClients.create(AcmClient.builder(), account, Region.US_EAST_1, baseUri);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri)) {
            String listener = listener(elb, ec2, certificate(acm, "main"));
            deploy("CreateStack", root, signIn("ListenerRule", listener, null, "one", 1), "CREATE_COMPLETE");

            String failing = signIn("ListenerRule", listener, null, "two", 1).replaceFirst("\\}\\}$",
                    ",\"Refused\":{\"Type\":\"AWS::SSM::Parameter\",\"DependsOn\":\"Resource\","
                            + "\"Properties\":{\"Type\":\"String\",\"Value\":\"x\"}}}}");
            deploy("UpdateStack", caller(STACKS_ONLY, allow("elasticloadbalancing:ModifyRule"), readsClientOf("two")),
                    failing, "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: ssm:PutParameter"));
        }
        deleteStack(root);
    }

    /** Floci changes the table itself and does not call the function the resource names, so the stack is asked. */
    @Test
    void aReplicaIsAddedAndRemovedOnlyByWhoMayChangeTheTable() {
        String update = "dynamodb:UpdateTable";
        try (DynamoDbClient dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), account, Region.US_EAST_1,
                baseUri)) {
            String table = "replicated-" + suffix;
            String arn = dynamoDb.createTable(request -> request.tableName(table).billingMode("PAY_PER_REQUEST")
                    .attributeDefinitions(key -> key.attributeName("pk").attributeType("S"))
                    .keySchema(key -> key.attributeName("pk").keyType("HASH"))).tableDescription().tableArn();
            String west = replica(table, "us-west-2");

            assertCreateRefused(caller(STACKS_ONLY), west, update, table);
            deleteStack(root);
            assertCreateRefused(caller(STACKS_ONLY, statement("Allow", update, arn + "-other")), west, update, table);
            deleteStack(root);
            assertEquals(Set.of(), replicas(dynamoDb, table));
            deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", update, arn),
                    addsReplica(arn.replace("us-east-1", "us-west-2")), makesReplicationRole()), west,
                    "CREATE_COMPLETE");

            assertUpdateRefused(replica(table, "eu-west-1"), update, allow("dynamodb:UpdateItem"));
            assertEquals(Set.of("us-west-2"), replicas(dynamoDb, table));

            assertDeleteRefused(update, allow("dynamodb:DeleteTable"));
            assertDeleteRefused("dynamodb:DeleteTableReplica", statement("Allow", update, arn));
            assertEquals(Set.of("us-west-2"), replicas(dynamoDb, table));
            String inTheWest = arn.replace("us-east-1", "us-west-2");
            deleteStack(caller(STACKS_ONLY, statement("Allow", update, arn),
                    statement("Allow", "dynamodb:DeleteTableReplica", inTheWest),
                    statement("Allow", "dynamodb:DeleteTable", inTheWest)));
            assertEquals(Set.of(), replicas(dynamoDb, table));
        }
    }

    private void assertUpdateRefused(String template, String action, String... statements) {
        deploy("UpdateStack", caller(STACKS_ONLY, String.join(",", statements)), template,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertDeleteRefused(String action, String... statements) {
        cfn("DeleteStack", caller(STACKS_ONLY, String.join(",", statements))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }

    private static String replica(String table, String region) {
        return resource("Custom::DynamoDBReplica", "\"TableName\":\"" + table + "\",\"Region\":\"" + region + "\"");
    }

    /** What adding a replica needs on the table in the replica's Region. */
    private static String addsReplica(String arn) {
        return Stream.of("CreateTableReplica", "CreateTable", "Query", "Scan", "UpdateItem", "PutItem", "GetItem",
                "DeleteItem", "BatchWriteItem").map(action -> statement("Allow", "dynamodb:" + action, arn))
                .collect(Collectors.joining(","));
    }

    /** What an account's first replica needs beside that: DynamoDB creates the role that replicates its tables. */
    private String makesReplicationRole() {
        return statement("Allow", "iam:CreateServiceLinkedRole", "arn:aws:iam::" + account + ":role/aws-service-role/"
                + DynamoDbEnforcementFixtures.REPLICATION + "/" + DynamoDbEnforcementFixtures.REPLICATION_ROLE);
    }

    /** The Regions of the table's replicas beside its own. */
    private static Set<String> replicas(DynamoDbClient dynamoDb, String table) {
        return dynamoDb.describeTable(request -> request.tableName(table)).table().replicas().stream()
                .map(ReplicaDescription::regionName).filter(region -> !"us-east-1".equals(region))
                .collect(Collectors.toSet());
    }

    /** One address record in the zone, which the template names by its domain. */
    private String record(String kind, String name) {
        String record = "\"Name\":\"" + name + "." + domain + "\",\"Type\":\"A\",\"TTL\":\"60\","
                + "\"ResourceRecords\":[\"192.0.2.1\"]";
        return resource("AWS::Route53::" + kind, "\"HostedZoneName\":\"" + domain + ".\","
                + ("RecordSet".equals(kind) ? record : "\"RecordSets\":[{" + record + "}]"));
    }

    /** Allows changes of the zone's records of these names alone. */
    private String named(String... names) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + CHANGE + "\",\"Resource\":\"arn:aws:route53:::hostedzone/" + zone
                + "\",\"Condition\":{\"ForAnyValue:StringEquals\":{"
                + "\"route53:ChangeResourceRecordSetsNormalizedRecordNames\":["
                + List.of(names).stream().map(name -> "\"" + name + "." + domain + "\"")
                .collect(Collectors.joining(","))
                + "]}}}";
    }

    /** The names of the zone's records, those of the zone itself aside. */
    private Set<String> records() {
        return route53.listResourceRecordSets(request -> request.hostedZoneId(zone)).resourceRecordSets().stream()
                .filter(record -> !List.of("NS", "SOA").contains(record.typeAsString()))
                .map(ResourceRecordSet::name).collect(Collectors.toSet());
    }

    private String certificate(AcmClient acm, String name) {
        return acm.requestCertificate(request -> request.domainName(name + "." + domain)
                .keyAlgorithm(KeyAlgorithm.EC_PRIME256_V1)).certificateArn();
    }

    private static String listener(ElasticLoadBalancingV2Client elb, Ec2Client ec2, String certificate) {
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.8.0.0/16")).vpc().vpcId();
        String[] subnets = {subnet(ec2, vpc, "10.8.1.0/24", "us-east-1a"), subnet(ec2, vpc, "10.8.2.0/24",
                "us-east-1b")};
        String balancer = elb.createLoadBalancer(request -> request.name("lb-" + vpc.substring(4))
                .type(LoadBalancerTypeEnum.APPLICATION).scheme(LoadBalancerSchemeEnum.INTERNAL).subnets(subnets))
                .loadBalancers().getFirst().loadBalancerArn();
        return elb.createListener(request -> request.loadBalancerArn(balancer).port(443).protocol(ProtocolEnum.HTTPS)
                .certificates(Certificate.builder().certificateArn(certificate).build())
                .defaultActions(action -> action.type(ActionTypeEnum.FIXED_RESPONSE)
                        .fixedResponseConfig(response -> response.statusCode("200")))).listeners().getFirst()
                .listenerArn();
    }

    /** A listener or rule that signs users in with the user pool, {@code number} being its port or priority. */
    private String signIn(String kind, String on, String certificate, String pool, int number) {
        String actions = "Actions\":[{\"Type\":\"authenticate-cognito\",\"Order\":1,"
                + "\"AuthenticateCognitoConfig\":{\"UserPoolArn\":\"" + pool(pool) + "\","
                + "\"UserPoolClientId\":\"client\",\"UserPoolDomain\":\"domain\"}},"
                + "{\"Type\":\"fixed-response\",\"Order\":2,\"FixedResponseConfig\":{\"StatusCode\":\"200\"}}]";
        return resource("AWS::ElasticLoadBalancingV2::" + kind, "ListenerRule".equals(kind)
                ? "\"ListenerArn\":\"" + on + "\",\"Priority\":" + number + ",\"Conditions\":[{"
                        + "\"Field\":\"path-pattern\",\"Values\":[\"/x\"]}],\"" + actions
                : "\"LoadBalancerArn\":\"" + on + "\",\"Port\":" + number + ",\"Protocol\":\"HTTPS\","
                        + "\"Certificates\":[{\"CertificateArn\":\"" + certificate + "\"}],\"Default" + actions);
    }

    private String pool(String name) {
        return "arn:aws:cognito-idp:us-east-1:" + account + ":userpool/us-east-1_" + name;
    }

    private String readsClientOf(String pool) {
        return statement("Allow", READ_CLIENT, pool(pool));
    }

    private static String subnet(Ec2Client ec2, String vpc, String cidr, String zone) {
        return ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr).availabilityZone(zone)).subnet()
                .subnetId();
    }

    private static String certificates(String listener, String certificate) {
        return resource("AWS::ElasticLoadBalancingV2::ListenerCertificate", "\"ListenerArn\":\"" + listener
                + "\",\"Certificates\":[{\"CertificateArn\":\"" + certificate + "\"}]");
    }

    /** The listener's certificates beside its default one. */
    private static Set<String> extra(ElasticLoadBalancingV2Client elb, String listener) {
        return elb.describeListenerCertificates(request -> request.listenerArn(listener)).certificates().stream()
                .filter(certificate -> !Boolean.TRUE.equals(certificate.isDefault()))
                .map(Certificate::certificateArn).collect(Collectors.toSet());
    }
}
