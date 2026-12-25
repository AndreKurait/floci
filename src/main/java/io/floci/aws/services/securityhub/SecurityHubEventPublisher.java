package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridge.EventBridgeService;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The "Security Hub Findings - Imported" events of the user guide's "EventBridge event formats for Security Hub CSPM":
 * one for each finding BatchImportFindings or BatchUpdateFindings adds or changes. They are sent from a thread of their
 * own, in the order of the changes, so a rule's target that calls Security Hub never waits on the call that made one.
 */
@ApplicationScoped
public class SecurityHubEventPublisher {

    static final String SOURCE = "aws.securityhub";
    static final String IMPORTED = "Security Hub Findings - Imported";

    private final EventBridgeService eventBridgeService;
    private final ExecutorService deliveries = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("securityhub-events").factory());

    @Inject
    public SecurityHubEventPublisher(EventBridgeService eventBridgeService) {
        this.eventBridgeService = eventBridgeService;
    }

    @PreDestroy
    void shutdown() {
        deliveries.shutdownNow();
    }

    /** {@code finding} is new or changed in {@code account} and {@code region}. */
    void imported(String account, String region, JsonNode finding) {
        ObjectNode detail = JacksonConfig.jsonMapper().createObjectNode();
        detail.putArray("findings").add(finding);
        String event = detail.toString();
        String resource = finding.path("ProductArn").stringValue("") + "/" + finding.path("Id").stringValue("");
        deliveries.execute(() -> RequestScopes.runAs(account, region, () ->
                eventBridgeService.publishServiceEvent(SOURCE, IMPORTED, event, resource, region)));
    }
}
