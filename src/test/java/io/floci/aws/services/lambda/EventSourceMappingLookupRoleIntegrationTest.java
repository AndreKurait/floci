package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EventSourceFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateEventSourceMappingRequest;
import software.amazon.awssdk.services.lambda.model.EndPointType;
import software.amazon.awssdk.services.lambda.model.EventSourcePosition;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.SourceAccessType;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, CreateEventSourceMapping refuses an Amazon MQ broker, an Amazon MSK cluster and an Amazon
 * DocumentDB cluster to a function whose role may not make the request Lambda makes for it first, and a source that
 * does not exist to one whose role may, in the words AWS's evaluation suite recorded AWS refusing them in.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventSourceMappingLookupRoleIntegrationTest {

    private static final String ACCOUNT = "585858585861";
    private static final String OTHER_ACCOUNT = "585858585862";
    private static final Region REGION = Region.US_EAST_1;
    private static final String READ_SECRET = "secretsmanager:GetSecretValue";
    private static final String NOT_ASSUMABLE = "The role defined for the function cannot be assumed by Lambda.";

    /** A source with what a role is allowed on it, and on everything, each of which is enough. */
    enum Source {
        BROKER("mq", "broker:orders:b-00000000-0000-0000-0000-000000000000", "Cannot access broker eventSourceArn. "
                + "Please ensure the role can perform the DescribeBroker action on your broker in IAM.",
                "The broker resource: eventSourceArn you requested does not exist.",
                List.of("mq:DescribeBroker")),
        CLUSTER("kafka", "cluster/orders/00000000-0000-0000-0000-000000000000-2", "Cannot access cluster %s. Please "
                + "ensure the role can perform the DescribeClusterV2 (recommended) or DescribeCluster and "
                + "GetBootstrapBrokers actions on your cluster in IAM.",
                "The cluster resource: %s you requested does not exist.",
                List.of("kafka:DescribeClusterV2"), List.of("kafka:DescribeCluster", "kafka:GetBootstrapBrokers")),
        DOCUMENTS("rds", "cluster:orders", "Cannot access secret manager, please ensure the role can perform the "
                + "'secretsmanager:GetSecretValue' action on your cluster in IAM.",
                "Lambda received ResourceNotFoundException from Secrets Manager.", List.of(READ_SECRET));

        private final String service;
        private final String resource;
        private final String refusal;
        private final String absence;
        private final List<List<String>> enough;

        @SafeVarargs
        Source(String service, String resource, String refusal, String absence, List<String>... enough) {
            this.service = service;
            this.resource = resource;
            this.refusal = refusal;
            this.absence = absence;
            this.enough = List.of(enough);
        }

        /** The ARN of one there is not. */
        String in(String account) {
            return "arn:aws:" + service + ":" + REGION.id() + ":" + account + ":" + resource;
        }
    }

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("esm-lookup");
    private final String secret = secretIn(ACCOUNT);
    private String role;
    private IamClient iam;
    private LambdaClient lambda;

    @BeforeEach
    void createFunction() {
        role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", name,
                IamTestPolicies.LAMBDA_TRUST_POLICY, IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        iam = client(IamClient.builder(), ACCOUNT);
        lambda = client(LambdaClient.builder(), ACCOUNT);
        lambda.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                .code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';")))));
        cleanup.register(() -> lambda.deleteFunction(r -> r.functionName(name)));
    }

    @ParameterizedTest
    @EnumSource
    void aSourceIsMappedOnlyToARoleThatMayLookItUp(Source source) {
        String arn = createSource(source);
        String held = createSecret(ACCOUNT);
        String used = source == Source.DOCUMENTS ? held : arn;

        assertRefused(source, arn, held);
        for (List<String> actions : source.enough) {
            for (String missing : actions) {
                putPolicy(actions.stream().filter(action -> !action.equals(missing))
                        .map(action -> allowOn(action, used)).toList());
                assertRefused(source, arn, held);
            }
            putPolicy(actions.stream().map(action -> allowOn(action, used + "-other")).toList());
            assertRefused(source, arn, held);
        }
        assertEquals(List.of(), mapped());

        for (List<String> actions : source.enough) {
            putPolicy(actions.stream().map(action -> allowOn(action, used)).toList());
            String uuid = map(source, arn, held);
            assertEquals(List.of(uuid), mapped());
            lambda.deleteEventSourceMapping(r -> r.uuid(uuid));
        }
    }

    @ParameterizedTest
    @EnumSource
    void aRoleThatMayLookASourceUpIsToldItDoesNotExist(Source source) {
        String arn = source.in(ACCOUNT);
        putPolicy(List.of(statement("Allow", "*", "*")));

        LambdaException refused = assertThrows(LambdaException.class, () -> map(source, arn, secret));

        assertEquals(source == Source.DOCUMENTS ? "InvalidParameterValueException" : "ResourceNotFoundException",
                refused.awsErrorDetails().errorCode());
        assertEquals(source.absence.formatted(arn), refused.awsErrorDetails().errorMessage());
        assertEquals(List.of(), mapped());
    }

    @ParameterizedTest
    @EnumSource
    void aSourceIsMappedOnlyToARoleLambdaMayAssume(Source source) {
        putPolicy(List.of(statement("Allow", "*", "*")));
        iam.updateAssumeRolePolicy(r -> r.roleName(name).policyDocument(
                IamTestPolicies.LAMBDA_TRUST_POLICY.replace("lambda.amazonaws.com", "ec2.amazonaws.com")));

        InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                () -> map(source, source.in(ACCOUNT), secret));

        assertEquals(NOT_ASSUMABLE, refused.awsErrorDetails().errorMessage());
    }

    @ParameterizedTest
    @EnumSource(value = Source.class, names = "DOCUMENTS", mode = EnumSource.Mode.EXCLUDE)
    void aSourceTheRoleWasNotCheckedOnIsRefused(Source source) {
        String arn = source.in(ACCOUNT);
        putPolicy(List.of(statement("Allow", "*", "*"), statement("Deny", "*", arn)));

        assertRefused(source, arn, secret);
        for (String other : List.of(arn.replace("arn:aws:", "arn:aws-cn:"), source.in(OTHER_ACCOUNT))) {
            assertRefused(source, other, secret);
        }
    }

    @Test
    void aMissingDatabaseIsRefusedBeforeTheRoleIsAskedAbout() {
        InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                () -> map(r -> r.eventSourceArn(Source.DOCUMENTS.in(ACCOUNT))
                        .startingPosition(EventSourcePosition.LATEST)
                        .sourceAccessConfigurations(s -> s.type(SourceAccessType.BASIC_AUTH).uri(secret))));

        assertEquals("Invalid parameters: documentDBEventSourceConfig, databaseName",
                refused.awsErrorDetails().errorMessage());
    }

    /** A secret's own policy decides with the role's, in another account too, and whichever way the mapping names it. */
    @Test
    void theSecretOfADocumentDbClusterIsCheckedAsTheRoleWouldReadIt() {
        String cluster = Source.DOCUMENTS.in(ACCOUNT);
        String own = createSecret(ACCOUNT);
        String theirs = createSecret(OTHER_ACCOUNT);
        putPolicy(List.of(statement("Allow", READ_SECRET, own), statement("Allow", READ_SECRET, theirs)));

        map(Source.DOCUMENTS, cluster, own);
        map(Source.DOCUMENTS, cluster, name);
        assertRefused(Source.DOCUMENTS, cluster, theirs);
        secrets(OTHER_ACCOUNT).putResourcePolicy(r -> r.secretId(theirs).resourcePolicy(policyFor("Allow")));
        map(Source.DOCUMENTS, cluster, theirs);

        secrets(ACCOUNT).putResourcePolicy(r -> r.secretId(own).resourcePolicy(policyFor("Deny")));
        assertRefused(Source.DOCUMENTS, cluster, own);
        assertRefused(Source.DOCUMENTS, cluster, name);
    }

    /** Nothing records AWS refusing these, so they are kept as they are with enforcement off. */
    @Test
    void aSourceNoRefusalIsRecordedForIsMappedToAnyRole() {
        map(r -> r.topics("orders").startingPosition(EventSourcePosition.LATEST).eventSourceArn("arn:aws:kafka:"
                + REGION.id() + ":" + ACCOUNT + ":vpc-connection/" + OTHER_ACCOUNT + "/orders/"
                + "00000000-0000-0000-0000-000000000000-2"));
        map(r -> r.topics("orders").startingPosition(EventSourcePosition.LATEST)
                .sourceAccessConfigurations(s -> s.type(SourceAccessType.BASIC_AUTH).uri(secret))
                .selfManagedEventSource(s -> s.endpoints(
                        Map.of(EndPointType.KAFKA_BOOTSTRAP_SERVERS, List.of("broker.example.com:9092")))));
        map(r -> r.eventSourceArn(Source.DOCUMENTS.in(ACCOUNT)).startingPosition(EventSourcePosition.LATEST)
                .documentDBEventSourceConfig(d -> d.databaseName("orders")));
    }

    private void assertRefused(Source source, String arn, String secretId) {
        InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                () -> map(source, arn, secretId), arn);
        assertEquals(400, refused.statusCode());
        assertEquals(source.refusal.formatted(arn), refused.awsErrorDetails().errorMessage());
    }

    private String map(Source source, String arn, String secretId) {
        return map(r -> {
            r.eventSourceArn(arn).sourceAccessConfigurations(s -> s.type(SourceAccessType.BASIC_AUTH).uri(secretId));
            switch (source) {
                case BROKER -> r.queues("orders");
                case CLUSTER -> r.topics("orders").startingPosition(EventSourcePosition.LATEST);
                case DOCUMENTS -> r.startingPosition(EventSourcePosition.LATEST)
                        .documentDBEventSourceConfig(d -> d.databaseName("orders"));
            }
        });
    }

    private String map(Consumer<CreateEventSourceMappingRequest.Builder> source) {
        String uuid = lambda.createEventSourceMapping(r -> source.accept(r.functionName(name))).uuid();
        cleanup.register(() -> {
            if (mapped().contains(uuid)) {
                lambda.deleteEventSourceMapping(r -> r.uuid(uuid));
            }
        });
        return uuid;
    }

    private List<String> mapped() {
        return lambda.listEventSourceMappings(r -> r.functionName(name)).eventSourceMappings().stream()
                .map(mapping -> mapping.uuid()).toList();
    }

    /** The Service Reference gives kafka:GetBootstrapBrokers no resource type, so a policy allows it on everything. */
    private static String allowOn(String action, String arn) {
        return statement("Allow", action, action.equals("kafka:GetBootstrapBrokers") ? "*" : arn);
    }

    private void putPolicy(List<String> statements) {
        String policy = statements.isEmpty() ? IamTestPolicies.EMPTY_POLICY_DOCUMENT
                : policyOf(String.join(",", statements));
        iam.putRolePolicy(r -> r.roleName(name).policyName("p").policyDocument(policy));
    }

    private String policyFor(String effect) {
        return policyOf("""
                {"Effect":"%s","Principal":{"AWS":"%s"},"Action":"%s","Resource":"*"}"""
                .formatted(effect, role, READ_SECRET));
    }

    /** The ARN of a secret of {@code account} there is not: AWS asks for the permission before it looks for it. */
    private static String secretIn(String account) {
        return "arn:aws:secretsmanager:" + REGION.id() + ":" + account + ":secret:absent-AbCdEf";
    }

    /** The ARN of a source of the function's account; Floci looks no DocumentDB cluster up. */
    private String createSource(Source source) {
        return switch (source) {
            case BROKER -> EventSourceFixtures.createBroker(cleanup, ACCOUNT, REGION.id(), name);
            case CLUSTER -> EventSourceFixtures.createCluster(cleanup, ACCOUNT, REGION.id(), name);
            case DOCUMENTS -> source.in(ACCOUNT);
        };
    }

    private String createSecret(String account) {
        SecretsManagerClient secrets = secrets(account);
        String arn = secrets.createSecret(r -> r.name(name).secretString("{}")).arn();
        cleanup.register(() -> secrets.deleteSecret(r -> r.secretId(arn).forceDeleteWithoutRecovery(true)));
        return arn;
    }

    private SecretsManagerClient secrets(String account) {
        return client(SecretsManagerClient.builder(), account);
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder, String account) {
        C client = AwsTestClients.create(builder, account, REGION, endpoint);
        cleanup.register(client::close);
        return client;
    }
}
