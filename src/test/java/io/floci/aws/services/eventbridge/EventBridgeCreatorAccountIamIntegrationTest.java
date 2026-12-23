package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.EventBridgeException;
import software.amazon.awssdk.services.eventbridge.model.Tag;

import java.util.Optional;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@code events:creatorAccount} is the account that created the rule a request names, and the caller's own on the
 * {@code PutRule} creating one: "For creatorAccount, use the account ID for the account that created the rule"
 * (EventBridge user guide, "Using IAM policy conditions in Amazon EventBridge").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeCreatorAccountIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String PATTERN = "{\"source\":[\"creator\"]}";

    private final String bus = "creator-" + suffix();
    private EventBridgeClient root;

    @Inject
    EventBridgeService eventBridge;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void createBus() {
        root = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
        root.createEventBus(r -> r.name(bus));
    }

    @AfterEach
    void deleteBus() {
        root.listRules(r -> r.eventBusName(bus)).rules()
                .forEach(rule -> root.deleteRule(r -> r.name(rule.name()).eventBusName(bus)));
        root.deleteEventBus(r -> r.name(bus));
        root.close();
    }

    @Test
    void aRuleIsItsCreatorsForEachOperationOnIt() {
        try (EventBridgeClient creator = userAllowedWhereTheCreatorIs("${aws:PrincipalAccount}")) {
            String arn = creator.putRule(r -> r.name("own").eventBusName(bus).eventPattern(PATTERN)
                    .tags(Tag.builder().key("team").value("a").build())).ruleArn();
            assertEquals(ACCOUNT, creator.describeRule(r -> r.name("own").eventBusName(bus)).createdBy());
            assertEquals(Optional.of(ACCOUNT), eventBridge.recorded(arn, "CreatedBy"));
            creator.putRule(r -> r.name("own").eventBusName(bus).eventPattern(PATTERN).description("again"));
            creator.disableRule(r -> r.name("own").eventBusName(bus));
            creator.deleteRule(r -> r.name("own").eventBusName(bus));
            assertEquals(Optional.empty(), eventBridge.recorded(arn, "CreatedBy"));
        }
    }

    @Test
    void aGrantForAnotherCreatorsRulesAllowsNeitherACreationNorAnExistingRule() {
        root.putRule(r -> r.name("own").eventBusName(bus).eventPattern(PATTERN));
        try (EventBridgeClient other = userAllowedWhereTheCreatorIs(OTHER_ACCOUNT)) {
            denied(() -> other.putRule(r -> r.name("new").eventBusName(bus).eventPattern(PATTERN)));
            denied(() -> other.putRule(r -> r.name("own").eventBusName(bus).eventPattern(PATTERN)));
            denied(() -> other.describeRule(r -> r.name("own").eventBusName(bus)));
            denied(() -> other.deleteRule(r -> r.name("own").eventBusName(bus)));
        }
    }

    private EventBridgeClient userAllowedWhereTheCreatorIs(String account) {
        String user = "creator-" + suffix();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), user);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "rules", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"events:*","Resource":"*",
                 "Condition":{"StringEquals":{"events:creatorAccount":"%s"}}}]}
                """.formatted(account));
        return AwsTestClients.create(EventBridgeClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    private static void denied(Runnable call) {
        EventBridgeException refusal = assertThrows(EventBridgeException.class, call::run);
        assertEquals("AccessDeniedException", refusal.awsErrorDetails().errorCode());
    }
}
