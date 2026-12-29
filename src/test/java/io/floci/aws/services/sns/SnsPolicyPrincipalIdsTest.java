package io.floci.aws.services.sns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** A topic keeps the unique ID of each user its policy names, through every write of its attributes. */
class SnsPolicyPrincipalIdsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:kept-principals";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"publish","Effect":"Allow","Principal":{"AWS":"%s"},\
            "Action":"sns:Publish","Resource":"%s"}]}""".formatted(DEV, TOPIC);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path tempDir;

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final InMemoryStorage<String, Topic> topics = new InMemoryStorage<>() {
        @Override
        public synchronized void put(String key, Topic value) {
            if (refuse.get()) {
                throw new IllegalStateException("the topic store refused the write");
            }
            super.put(key, value);
        }
    };
    private IamService iam;
    private IamUser dev;
    private SnsService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, regions, Clock.systemUTC());
        dev = iam.createUser("dev", "/");
        service = new SnsService(new AccountAwareStorageBackend<>(topics, null, ACCOUNT), new InMemoryStorage<>(),
                regions, mock(SqsService.class), mock(LambdaService.class), allowServiceCalls(),
                AllowingAuthorizers::allowQueueKeys);
        service.policyPrincipals(iam);
        service.createTopic("kept-principals", Map.of("Policy", POLICY), Map.of(), REGION);
    }

    @Test
    void aPolicyGivenAtTheCreateIsShownAsGivenWhileItsUserIsThere() {
        assertEquals(POLICY, shown());
        assertEquals(POLICY, service.findTopicPolicy(TOPIC).orElseThrow());
    }

    @Test
    void anotherAttributeOrStatementLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();

        service.setTopicAttributes(TOPIC, "DisplayName", "after", REGION);
        assertEquals(dev.getUserId(), principal(0));
        service.addPermission(TOPIC, "added", List.of("111122223333"), List.of("Subscribe"), REGION);
        assertEquals(dev.getUserId(), principal(0));
        service.removePermission(TOPIC, "added", REGION);
        assertEquals(dev.getUserId(), principal(0));
        service.removeTopicAttribute(TOPIC, "DisplayName", REGION);
        assertEquals(dev.getUserId(), principal(0));
    }

    @Test
    void aRefusedWriteLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.setTopicAttributes(TOPIC, "Policy", POLICY, REGION));

        assertEquals(dev.getUserId(), principal(0));
        refuse.set(false);
        service.setTopicAttributes(TOPIC, "Policy", POLICY, REGION);
        assertEquals(DEV, principal(0));
    }

    /** A user renamed keeps its ID, so the policy shows its new ARN, and not the user made under the old name. */
    @Test
    void aRenamedUserIsShownUnderItsNewArn() {
        iam.updateUser("dev", "developer", "/team/");
        iam.createUser("dev", "/");

        assertEquals("arn:aws:iam::000000000000:user/team/developer", principal(0));
    }

    /** The IDs are stored with the topic, and one stored before they were kept is read as it is. */
    @Test
    void theIdsAreStoredWithTheTopic() {
        makeDevAgain();
        Topic held = topics.scan(key -> true).getFirst();
        Topic stored = JSON.readValue(JSON.writeValueAsString(held), Topic.class);

        assertEquals(Map.of(DEV, dev.getUserId()), stored.getPolicyPrincipalIds());

        held.setPolicyPrincipalIds(null);
        assertEquals(POLICY, shown());
    }

    @Test
    void aTopicThatLosesItsPolicyKeepsNoId() {
        service.removeTopicAttribute(TOPIC, "Policy", REGION);

        assertNull(topics.scan(key -> true).getFirst().getPolicyPrincipalIds());
    }

    private void makeDevAgain() {
        iam.deleteUser("dev");
        iam.createUser("dev", "/");
    }

    private String shown() {
        return service.getTopicAttributes(TOPIC, REGION).get("Policy");
    }

    private String principal(int statement) {
        JsonNode policy = JSON.readTree(shown());
        assertEquals(policy, JSON.readTree(service.findTopicPolicy(TOPIC).orElseThrow()));
        return policy.at("/Statement/" + statement + "/Principal/AWS").stringValue();
    }
}
