package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ssm.model.Command;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SsmCommandServiceAccountPurgeTest {
    private static final String REGION = "us-east-1";
    private static final String INSTANCE = "i-0123456789abcdef0";
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String DOCUMENT = """
            {"schemaVersion":"2.2","parameters":{},"mainSteps":[
              {"action":"aws:runShellScript","name":"first","inputs":{"runCommand":["echo original"]}}
            ]}
            """;
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RegionResolver regions = mock(RegionResolver.class);
    private SsmCommandService service;

    @BeforeEach
    void createService() {
        when(regions.getRegion()).thenReturn(REGION);
        SsmService documents = mock(SsmService.class);
        when(documents.getDocument("Custom", REGION)).thenReturn(new SsmDocument("Custom", DOCUMENT, "Command"));
        service = new SsmCommandService(new InMemoryStorageFactory("000000000000"), mapper, regions,
                mock(SsmDirectCommandExecutor.class), documents, false);
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    @Test
    void purgeAccountDropsTheCommandsQueuedForTheAccountsNodesAndNoneOfAnotherAccount() {
        queueCommand(CLOSED);
        queueCommand(OTHER);

        service.purgeAccount(CLOSED);

        as(CLOSED);
        assertTrue(service.getMessages(INSTANCE, "legacy", 30).isEmpty());
        as(OTHER);
        assertEquals(1, service.getMessages(INSTANCE, "legacy", 30).size());
    }

    @Test
    void purgeAccountForgetsTheMessagesAlreadyHandedToTheAccountsAgents() {
        Command closed = queueCommand(CLOSED);
        String closedMessage = firstMessageId();
        Command other = queueCommand(OTHER);
        String otherMessage = firstMessageId();

        service.purgeAccount(CLOSED);

        as(CLOSED);
        service.acknowledgeMessage(closedMessage);
        assertEquals("Pending", status(closed));
        as(OTHER);
        service.acknowledgeMessage(otherMessage);
        assertEquals("InProgress", status(other));
    }

    @Test
    void purgeAccountEndsTheAccountsGatewayConnectionsAndNoneOfAnotherAccount() {
        as(CLOSED);
        service.messageGatewayOpened(INSTANCE, REGION, UUID.randomUUID());
        as(OTHER);
        service.messageGatewayOpened(INSTANCE, REGION, UUID.randomUUID());

        service.purgeAccount(CLOSED);

        as(CLOSED);
        assertFalse(service.messageGatewayConnected(INSTANCE, REGION));
        as(OTHER);
        assertTrue(service.messageGatewayConnected(INSTANCE, REGION));
    }

    private void as(String account) {
        when(regions.getAccountId()).thenReturn(account);
    }

    private Command queueCommand(String account) {
        as(account);
        service.updateInstanceInformation(mapper.createObjectNode().put("InstanceId", INSTANCE), REGION);
        ObjectNode request = mapper.createObjectNode().put("DocumentName", "Custom").put("TimeoutSeconds", 30);
        request.putArray("InstanceIds").add(INSTANCE);
        return service.sendCommand(request, REGION);
    }

    private String firstMessageId() {
        List<Map<String, Object>> messages = service.getMessages(INSTANCE, "legacy", 30);
        assertEquals(1, messages.size());
        return (String) messages.getFirst().get("MessageId");
    }

    private String status(Command command) {
        return service.getCommandInvocation(command.getCommandId(), INSTANCE, REGION).getStatus();
    }
}
