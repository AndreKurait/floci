package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eventbridge.model.ApiDestination;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.eventbridge.model.ArchivedEvent;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.eventbridge.model.EventBus;
import io.floci.aws.services.eventbridge.model.Replay;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** EventBridge resources saved before stores kept accounts apart; targets and archived events go with their parent. */
class EventBridgeLegacyOwnerTest extends LegacyOwnerContract {

    private static final String RULES = "eventbridge-rules.json";
    private static final String REPLAYS = "eventbridge-replays.json";

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn("eventbridge-buses.json", "bus:" + REGION + ":orders", "events", "event-bus/orders",
                        arn -> new EventBus("orders", arn, null, Instant.EPOCH)),
                Saved.byArn(RULES, "rule:" + REGION + ":default/nightly", "events", "rule/nightly",
                        arn -> rule(arn, null)),
                Saved.byArn("eventbridge-archives.json", "archive:" + REGION + ":billing", "events",
                        "archive/billing", EventBridgeLegacyOwnerTest::archive),
                Saved.byArn(REPLAYS, "replay:" + REGION + ":rerun", "events", "replay/rerun",
                        arn -> replay(arn, null)),
                Saved.byArn("eventbridge-connections.json", "connection:" + REGION + ":saved", "events",
                        "connection/saved/abc", EventBridgeLegacyOwnerTest::connection),
                Saved.byArn("eventbridge-api-destinations.json", "api-destination:" + REGION + ":hook", "events",
                        "api-destination/hook/def", EventBridgeLegacyOwnerTest::destination));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(
                new Follower("eventbridge-targets.json", "rule:" + REGION + ":default/nightly",
                        List.of(new Target("t1", "arn:aws:sqs:" + REGION + ":" + OWNER + ":queue", null, null))),
                new Follower("eventbridge-archived-events.json", "archivedEvents:" + REGION + ":billing",
                        List.of(new ArchivedEvent())));
    }

    @Override
    protected void start(StorageFactory stores) {
        new EventBridgeService(stores, null, regions, JacksonConfig.jsonMapper(), null, null, null, null, null, null,
                allowServiceRoles())
                .init();
    }

    /** A rule and a replay keep the account they were made in, which tells the owner of one saved without an ARN. */
    @Test
    void aRuleOrAReplayWithoutAnArnGoesToTheAccountItWasMadeIn() {
        raw(RULES).put("rule:" + REGION + ":default/nightly", rule(null, OWNER));
        raw(REPLAYS).put("replay:" + REGION + ":rerun", replay(null, OWNER));

        start();

        assertEquals(Set.of(OWNER + "/rule:" + REGION + ":default/nightly"), raw(RULES).keys());
        assertEquals(Set.of(OWNER + "/replay:" + REGION + ":rerun"), raw(REPLAYS).keys());
    }

    private static Rule rule(String arn, String account) {
        Rule rule = new Rule();
        rule.setName("nightly");
        rule.setEventBusName("default");
        rule.setArn(arn);
        rule.setAccountId(account);
        return rule;
    }

    private static Archive archive(String arn) {
        Archive archive = new Archive();
        archive.setArchiveName("billing");
        archive.setArchiveArn(arn);
        return archive;
    }

    private static Replay replay(String arn, String account) {
        Replay replay = new Replay();
        replay.setReplayName("rerun");
        replay.setReplayArn(arn);
        replay.setAccountId(account);
        return replay;
    }

    private static Connection connection(String arn) {
        Connection connection = new Connection();
        connection.setName("saved");
        connection.setConnectionArn(arn);
        return connection;
    }

    private static ApiDestination destination(String arn) {
        ApiDestination destination = new ApiDestination();
        destination.setName("hook");
        destination.setArn(arn);
        return destination;
    }
}
