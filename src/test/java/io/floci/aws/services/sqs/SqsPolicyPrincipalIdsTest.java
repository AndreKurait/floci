package io.floci.aws.services.sqs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A queue keeps the unique ID of each user its policy names, through every write of its attributes. */
class SqsPolicyPrincipalIdsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:kept-principals";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"send","Effect":"Allow","Principal":{"AWS":"%s"},\
            "Action":"sqs:SendMessage","Resource":"%s"}]}""".formatted(DEV, QUEUE);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TempDir
    Path tempDir;

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final InMemoryStorage<String, Queue> queues = new InMemoryStorage<>() {
        @Override
        public synchronized void put(String key, Queue value) {
            if (refuse.get()) {
                throw new IllegalStateException("the queue store refused the write");
            }
            super.put(key, value);
        }
    };
    private IamService iam;
    private IamUser dev;
    private SqsService service;
    private String url;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(tempDir, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, new RegionResolver(REGION, ACCOUNT),
                Clock.systemUTC());
        dev = iam.createUser("dev", "/");
        service = new SqsService(queues, 30, 1048576, "http://sqs.example", Clock.systemUTC(), null, iam);
        url = service.createQueue("kept-principals", Map.of("Policy", POLICY), Map.of(), REGION).getQueueUrl();
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    @Test
    void aPolicyGivenAtTheCreateIsShownAsGivenWhileItsUserIsThere() {
        assertEquals(POLICY, shown());
        assertEquals(POLICY, service.findQueuePolicy(QUEUE).orElseThrow());
    }

    @Test
    void anotherAttributeOrStatementLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();

        service.setQueueAttributes(url, Map.of("DelaySeconds", "3"), REGION);
        assertEquals(dev.getUserId(), principal(0));
        service.addPermission(url, "added", List.of("111122223333"), List.of("ReceiveMessage"), REGION);
        assertEquals(dev.getUserId(), principal(0));
        assertEquals("arn:aws:iam::111122223333:root", JSON.readTree(shown())
                .at("/Statement/1/Principal/AWS/0").stringValue());
        service.removePermission(url, "added", REGION);
        assertEquals(dev.getUserId(), principal(0));
    }

    @Test
    void aRefusedWriteLeavesTheUserThePolicyWasWrittenFor() {
        makeDevAgain();
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.setQueueAttributes(url, Map.of("Policy", POLICY), REGION));

        assertEquals(dev.getUserId(), principal(0));
        refuse.set(false);
        service.setQueueAttributes(url, Map.of("Policy", POLICY), REGION);
        assertEquals(DEV, principal(0));
    }

    /** A user renamed keeps its ID, so the policy shows its new ARN, and not the user made under the old name. */
    @Test
    void aRenamedUserIsShownUnderItsNewArn() {
        iam.updateUser("dev", "developer", "/team/");
        iam.createUser("dev", "/");

        assertEquals("arn:aws:iam::000000000000:user/team/developer", principal(0));
    }

    /** The IDs are stored with the queue, and one stored before they were kept is read as it is. */
    @Test
    void theIdsAreStoredWithTheQueue() {
        makeDevAgain();
        Queue stored = JSON.readValue(JSON.writeValueAsString(queues.scan(key -> true).getFirst()), Queue.class);

        assertEquals(Map.of(DEV, dev.getUserId()), stored.getPolicyPrincipalIds());

        Queue older = queues.scan(key -> true).getFirst();
        older.setPolicyPrincipalIds(null);
        assertEquals(POLICY, shown());
    }

    @Test
    void aQueueThatLosesItsPolicyKeepsNoId() {
        service.removePermission(url, "send", REGION);

        assertNull(shown());
        assertNull(queues.scan(key -> true).getFirst().getPolicyPrincipalIds());
    }

    private void makeDevAgain() {
        iam.deleteUser("dev");
        iam.createUser("dev", "/");
    }

    private String shown() {
        return service.getQueueAttributes(url, List.of("Policy"), REGION).get("Policy");
    }

    private String principal(int statement) {
        JsonNode policy = JSON.readTree(shown());
        assertEquals(policy, JSON.readTree(service.findQueuePolicy(QUEUE).orElseThrow()));
        return policy.at("/Statement/" + statement + "/Principal/AWS").stringValue();
    }
}
