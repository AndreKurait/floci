package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Parameter;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.FAILING_RESOURCE_REASON;
import static io.floci.aws.testing.CfnStackWaits.failedResourceReason;
import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update of a stack whose previous template reads a parameter that is gone from Parameter Store. The stack keeps what
 * its {@code {{resolve:ssm:...}}} references had in its last deployment, which AWS documents nothing of; what the
 * update's own template reads has to be there
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/dynamic-references-ssm.html).
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationGoneParameterIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String LITERALS = settings("300", "OutgoingBytes", "mod");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-gone-parameter");

    @Inject
    CloudFormationService cloudFormationService;

    @Inject
    RdsService rdsService;

    @Test
    void anUpdateAndItsRollbackHaveTheValuesOfThePreviousDeployment() {
        putParameters("200", "IncomingBytes", "ddl");
        Stack created = stack.create(template(references(), ""));
        assertHeld(created, "200", "IncomingBytes", "ddl");
        deleteParameters();

        stack.update(template(LITERALS, failingResourceAfter("Clusters")), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
        assertHeld(created, "200", "IncomingBytes", "ddl");
        assertEquals(kept("200", "IncomingBytes", "ddl"), keptValues());

        stack.update(template(LITERALS, ""), "UPDATE_COMPLETE");

        assertHeld(created, "300", "OutgoingBytes", "mod");
        assertEquals(Map.of(), keptValues());
    }

    @Test
    void anUpdateWhoseOwnTemplateReadsAGoneParameterFails() {
        putParameters("200", "IncomingBytes", "ddl");
        Stack created = stack.create(template(references(), ""));
        deleteParameters();

        stack.update(template(references(), "").replace("\"ShardCount\": 1", "\"ShardCount\": 2"),
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString("not found"));
        assertHeld(created, "200", "IncomingBytes", "ddl");
        assertEquals(kept("200", "IncomingBytes", "ddl"), keptValues());
    }

    /** What a stack of an older Floci has: the update fails on the first value it cannot read, as it did then. */
    @Test
    void aStackThatKeptNoValuesNeedsTheParametersOfItsPreviousTemplate() {
        putParameters("200", "IncomingBytes", "ddl");
        Stack created = stack.create(template(references(), ""));
        deleteParameters();
        cloudFormationService.describeStacks(stack.name(), REGION).getFirst().replaceSsmReferenceValues(Map.of());

        stack.update(template(LITERALS, ""), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString("not found"));
        assertHeld(created, "200", "IncomingBytes", "ddl");
    }

    @Test
    void theValuesAreThoseOfTheLastUpdateThatCompleted() {
        putParameters("200", "IncomingBytes", "ddl");
        Stack created = stack.create(template(references(), ""));
        putParameters("250", "OutgoingBytes", "all");
        stack.update(template(references(), ""), "UPDATE_COMPLETE");
        assertHeld(created, "250", "OutgoingBytes", "all");
        assertEquals(kept("250", "OutgoingBytes", "all"), keptValues());
        deleteParameters();

        stack.update(template(LITERALS, failingResourceAfter("Clusters")), "UPDATE_ROLLBACK_COMPLETE");

        assertHeld(created, "250", "OutgoingBytes", "all");
    }

    /** Of an update that is rolled back at once, and of one that is not until RollbackStack. */
    @Test
    void aDatabaseGoesBackToTheUserAndThePasswordItHad() {
        put("user", "dbadmin");
        put("password", "password123");
        String template = """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "%1$s",
                    "MasterUserPassword": "%2$s"}},
                  "Cluster": {"Type": "AWS::RDS::DBCluster", "DependsOn": "Db", "Properties": {
                    "Engine": "aurora-postgresql", "MasterUsername": "%1$s", "MasterUserPassword": "%2$s"}}%3$s
                }, "Outputs": {"Db": {"Value": {"Ref": "Db"}}, "Cluster": {"Value": {"Ref": "Cluster"}}}}""";
        Stack created = stack.create(template.formatted(reference("user"), reference("password"), ""));
        List<String> made = databases(created);
        assertCredentials(created, "password123");
        deleteParameters();
        String update = template.formatted("dbadmin", "changed-Pw-456", failingResourceAfter("Cluster"));

        stack.update(update, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
        assertCredentials(created, "password123");

        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.updateStack(request -> request.stackName(stack.name()).disableRollback(true)
                .templateBody(update));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_FAILED");
        assertCredentials(created, "changed-Pw-456");
        cloudFormation.rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        assertCredentials(created, "password123");
        assertEquals(made, databases(created));
    }

    private void assertCredentials(Stack created, String password) {
        DbInstance instance = rdsService.getDbInstance(output(created, "Db"));
        DbCluster cluster = rdsService.getDbCluster(output(created, "Cluster"));
        assertEquals(List.of("dbadmin", password, "dbadmin", password), List.of(instance.getMasterUsername(),
                instance.getMasterPassword(), cluster.getMasterUsername(), cluster.getMasterPassword()));
    }

    private List<String> databases(Stack created) {
        return List.of(rdsService.getDbInstance(output(created, "Db")).getDbiResourceId(),
                rdsService.getDbCluster(output(created, "Cluster")).getDbClusterResourceId());
    }

    @Test
    void noSecretIsKeptOrShown() {
        SsmClient ssm = ssm();
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        String secret = stack.name() + "-secret";
        ssm.putParameter(request -> request.name(name("password")).value("secure-Pa55").type(ParameterType.SECURE_STRING));
        put("retention", "7");
        put("url", "https://plain");
        secrets.createSecret(request -> request.name(secret).secretString("{\"key\": \"managed-K3y\"}"));
        String template = """
                {"Resources": {
                  "Db": {"Type": "AWS::RDS::DBInstance", "Properties": {"Engine": "postgres",
                    "DBInstanceClass": "db.t3.micro", "AllocatedStorage": 20, "MasterUsername": "dbadmin",
                    "MasterUserPassword": "{{resolve:ssm-secure:%s}}", "BackupRetentionPeriod": "%s"}},
                  "Function": {"Type": "AWS::Lambda::Function", "Properties": {"Runtime": "nodejs20.x",
                    "Handler": "index.handler", "Role": "arn:aws:iam::000000000000:role/gone-parameter",
                    "Environment": {"Variables": {"BOTH":
                      "{{resolve:secretsmanager:%s:SecretString:key}} {{resolve:ssm:%s}}"}}}}%s
                }}""";
        String submitted = template.formatted(name("password"), reference("retention"), secret, name("url"), "");
        List<String> shown = new CopyOnWriteArrayList<>();
        try (LogCapture ignored = new LogCapture(shown)) {
            stack.create(submitted);
            Map<String, String> plain = Map.of(reference("retention"), "7", reference("url"), "https://plain");
            assertEquals(plain, keptValues());
            shown.add(storedStack());
            ssm.deleteParameter(request -> request.name(name("retention")));

            stack.update(template.formatted(name("password"), "9", secret, name("url"), failingResourceAfter("Db")),
                    "UPDATE_ROLLBACK_COMPLETE");

            assertThat(failedResourceReason(stack.name()), containsString(FAILING_RESOURCE_REASON));
            assertEquals(plain, keptValues());
            shown.add(storedStack());
        } finally {
            secrets.deleteSecret(request -> request.secretId(secret).forceDeleteWithoutRecovery(true));
        }
        assertTrue(shown.stream().anyMatch(text -> text.startsWith(CloudFormationService.class.getName())
                && text.contains(stack.name())), "the capture sees what the service logs of the stack");
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String described = cloudFormation.describeStacks(request -> request.stackName(stack.name())).toString()
                + cloudFormation.describeStackEvents(request -> request.stackName(stack.name())).toString();
        shown.add(described);
        for (String text : shown) {
            assertFalse(text.contains("secure-Pa55") || text.contains("managed-K3y"), text);
        }
        assertFalse(described.contains("https://plain"), described);
        assertEquals(submitted, cloudFormation.getTemplate(request -> request.stackName(stack.name())).templateBody());
    }

    private String storedStack() {
        return JacksonConfig.jsonMapper().writeValueAsString(
                cloudFormationService.describeStacks(stack.name(), REGION).getFirst());
    }

    private Map<String, String> keptValues() {
        return cloudFormationService.describeStacks(stack.name(), REGION).getFirst().ssmReferenceValuesSnapshot();
    }

    private Map<String, String> kept(String connections, String metric, String statement) {
        return Map.of(reference("connections"), connections, reference("metric"), metric,
                reference("statement"), statement);
    }

    private String references() {
        return settings(reference("connections"), reference("metric"), reference("statement"));
    }

    private static String settings(String connections, String metric, String statement) {
        return """
                  "Stream": {"Type": "AWS::Kinesis::Stream", "Properties": {"ShardCount": 1,
                    "DesiredShardLevelMetrics": ["%s"]}},
                  "Instances": {"Type": "AWS::RDS::DBParameterGroup", "Properties": {"Description": "g",
                    "Family": "postgres16", "Parameters": {"max_connections": "%s"}}},
                  "Clusters": {"Type": "AWS::RDS::DBClusterParameterGroup", "DependsOn": ["Stream", "Instances"],
                    "Properties": {"Description": "g", "Family": "aurora-postgresql16",
                      "Parameters": {"log_statement": "%s"}}}""".formatted(metric, connections, statement);
    }

    private static String template(String settings, String more) {
        return """
                {"Resources": {
                %s%s
                }, "Outputs": {"Stream": {"Value": {"Ref": "Stream"}}, "Instances": {"Value": {"Ref": "Instances"}},
                  "Clusters": {"Value": {"Ref": "Clusters"}}}}
                """.formatted(settings, more);
    }

    private void assertHeld(Stack created, String connections, String metric, String statement) {
        RdsClient rds = stack.client(RdsClient.builder());
        List<String> metrics = stack.client(KinesisClient.builder())
                .describeStreamSummary(request -> request.streamName(output(created, "Stream")))
                .streamDescriptionSummary().enhancedMonitoring().stream()
                .flatMap(monitoring -> monitoring.shardLevelMetricsAsStrings().stream()).toList();
        assertEquals(List.of(List.of(metric), Map.of("max_connections", connections), Map.of("log_statement", statement)),
                List.of(metrics,
                        values(rds.describeDBParameters(request -> request.source("user")
                                .dbParameterGroupName(output(created, "Instances"))).parameters()),
                        values(rds.describeDBClusterParameters(request -> request.source("user")
                                .dbClusterParameterGroupName(output(created, "Clusters"))).parameters())));
    }

    private static Map<String, String> values(List<Parameter> parameters) {
        return parameters.stream().collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }

    private void putParameters(String connections, String metric, String statement) {
        put("connections", connections);
        put("metric", metric);
        put("statement", statement);
    }

    private void put(String parameter, String value) {
        ssm().putParameter(request -> request.name(name(parameter)).value(value).type(ParameterType.STRING)
                .overwrite(true));
    }

    @AfterEach
    void deleteParameters() {
        ssm().deleteParameters(request -> request.names(Stream.of("connections", "metric", "statement", "retention",
                "url", "password", "user").map(this::name).toList()));
    }

    private String reference(String parameter) {
        return "{{resolve:ssm:" + name(parameter) + "}}";
    }

    private String name(String parameter) {
        return "/" + stack.name() + "/" + parameter;
    }

    private SsmClient ssm() {
        return stack.client(SsmClient.builder());
    }

    /** What Floci logs, at every level, until it is closed. */
    private static final class LogCapture extends Handler implements AutoCloseable {

        private final Logger root = Logger.getLogger("");
        private final Logger floci = Logger.getLogger("io.floci.aws");
        private final Level level = floci.getLevel();
        private final List<String> records;

        private LogCapture(List<String> records) {
            this.records = records;
            setLevel(Level.ALL);
            floci.setLevel(Level.ALL);
            root.addHandler(this);
        }

        @Override
        public void publish(LogRecord record) {
            records.add(record.getLoggerName() + " " + record.getMessage() + " " + Arrays.toString(record.getParameters())
                    + " " + record.getThrown());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            root.removeHandler(this);
            floci.setLevel(level);
        }
    }
}
