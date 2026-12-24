package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.net.URI;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * A request naming no resource is checked on the resource AWS is recorded to refuse it on: every one of the type it
 * lists. AWS's evaluation suite records it of most of these: a grant on one table refuses ListContributorInsights of
 * that very table on {@code table/*}, and one on a deployment group refuses ListDeployments of none on
 * {@code deploymentgroup:*}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RecordedRefusalIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "111122223333";
    private static final Region REGION = Region.EU_WEST_2;

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** An action, the resource of every one it lists, the one of a single thing, and a request naming none of them. */
    static Stream<Arguments> requests() {
        return Stream.of(
                arguments("states:ListStateMachines", "states:eu-west-2:%s:stateMachine:*",
                        "states:eu-west-2:%s:stateMachine:mine", sending(SfnClient.builder(), SfnClient::listStateMachines)),
                arguments("rds:DescribeDBInstances", "rds:eu-west-2:%s:db:*", "rds:eu-west-2:%s:db:mine",
                        sending(RdsClient.builder(), RdsClient::describeDBInstances)),
                arguments("ecr:DescribeRepositories", "ecr:eu-west-2:%s:repository/*", "ecr:eu-west-2:%s:repository/mine",
                        sending(EcrClient.builder(), EcrClient::describeRepositories)),
                arguments("events:ListRules", "events:eu-west-2:%s:rule/*", "events:eu-west-2:%s:rule/mine",
                        sending(EventBridgeClient.builder(), client -> client.listRules(request -> { }))),
                arguments("codedeploy:ListDeployments", "codedeploy:eu-west-2:%s:deploymentgroup:*",
                        "codedeploy:eu-west-2:%s:deploymentgroup:app/mine",
                        sending(CodeDeployClient.builder(), CodeDeployClient::listDeployments)),
                arguments("logs:DescribeLogGroups", "logs:eu-west-2:%s:log-group:*", "logs:eu-west-2:%s:log-group:mine:*",
                        sending(CloudWatchLogsClient.builder(),
                                client -> client.describeLogGroups(request -> request.logGroupNamePrefix("mine")))),
                arguments("ssm:DescribeParameters", "ssm:eu-west-2:%s:*", "ssm:eu-west-2:%s:parameter/*",
                        sending(SsmClient.builder(), SsmClient::describeParameters)),
                arguments("dynamodb:ListContributorInsights", "dynamodb:eu-west-2:%s:table/*",
                        "dynamodb:eu-west-2:%s:table/mine", sending(DynamoDbClient.builder(),
                                client -> client.listContributorInsights(request -> request.tableName("mine")))),
                arguments("iam:ListUsers", "iam::%s:user/*", "iam::%s:user/mine/*",
                        sending(IamClient.builder(), IamClient::listUsers)),
                arguments("iam:ListUsers", "iam::%s:user/mine/*", "iam::%s:user/other/*",
                        sending(IamClient.builder(), client -> client.listUsers(request -> request.pathPrefix("/mine/")))));
    }

    @ParameterizedTest(name = "{0} on {1}")
    @MethodSource("requests")
    void aRequestNamingNothingIsCheckedOnEveryOneOfWhatItLists(String action, String every, String one,
                                                               Consumer<UserCredentials> request) {
        String user = EnforcementFixtures.uniqueName("recorded");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user);

        allow(user, statement("Allow", action, "arn:aws:" + one.formatted(ACCOUNT)));
        assertRefused(request, credentials);
        allow(user, statement("Allow", action, "arn:aws:" + every.formatted(ACCOUNT)));
        assertAnswered(request, credentials);
        allow(user, statement("Allow", action, "*") + "," + statement("Deny", action, "arn:aws:" + every.formatted(ACCOUNT)));
        assertRefused(request, credentials);
    }

    private void allow(String user, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "p", policyOf(statements));
    }

    /** The caller may ask: the account has what is asked for, or its service says that it has not. */
    private static void assertAnswered(Consumer<UserCredentials> request, UserCredentials credentials) {
        try {
            request.accept(credentials);
        } catch (AwsServiceException e) {
            assertEquals("ResourceNotFoundException", e.awsErrorDetails().errorCode());
        }
    }

    private static void assertRefused(Consumer<UserCredentials> request, UserCredentials credentials) {
        String code = assertThrows(AwsServiceException.class, () -> request.accept(credentials)).awsErrorDetails().errorCode();
        assertTrue(code.startsWith("AccessDenied"), code);
    }

    /** The request as its caller sends it, signed with the credentials it is given. */
    private static <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends AutoCloseable>
            Consumer<UserCredentials> sending(B builder, Consumer<C> request) {
        return credentials -> {
            try (C client = AwsTestClients.create(builder, credentials.accessKeyId(), credentials.secretAccessKey(), REGION)) {
                request.accept(client);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }
}
