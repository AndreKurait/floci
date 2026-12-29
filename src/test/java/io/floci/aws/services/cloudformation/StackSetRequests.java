package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** The stack set requests of the Query API on stacks that deploy and go at once, without a server. */
final class StackSetRequests {

    static final String SET = "asked-set";
    static final String ADMINISTRATOR = "000000000000";
    static final String ACCOUNT = "222222222222";
    static final String REGION = "us-east-1";
    static final String TEMPLATE = "{\"Resources\":{}}";

    final CloudFormationService stacks = mock(CloudFormationService.class);
    final RegionResolver regions = spy(new RegionResolver(REGION, ADMINISTRATOR));
    final ManualClock clock = new ManualClock(Instant.parse("2031-05-06T07:08:09Z"));
    final StackSetService service;
    private final CloudFormationQueryHandler handler;

    StackSetRequests() {
        this(AllowingAuthorizers.allowStackRoles());
    }

    StackSetRequests(CloudFormationServiceRole administrationRoles) {
        when(stacks.deletedStackRetention()).thenReturn(Duration.ofSeconds(30));
        when(stacks.resolveTemplateBody(any(), any(), anyString())).thenAnswer(call -> call.getArgument(0));
        when(stacks.executeChangeSet(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(stacks.deleteStack(anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(stacks.stackStatus(anyString(), anyString(), anyString())).thenReturn("CREATE_COMPLETE");
        Stack deployed = new Stack();
        deployed.setStackId("stack-id");
        deployed.setStatus("CREATE_COMPLETE");
        when(stacks.describeStacks(anyString(), anyString(), anyString())).thenReturn(List.of(deployed));
        service = new StackSetService(stacks, new InMemoryStorageFactory(ADMINISTRATOR), null, regions,
                administrationRoles, clock);
        handler = new CloudFormationQueryHandler(stacks, service);
    }

    XmlPath answer(String action, MultivaluedMap<String, String> params) {
        try (Response response = handler.handle(action, params, REGION)) {
            assertEquals(200, response.getStatus(), () -> action + " answered " + response.getEntity());
            return XmlPath.from((String) response.getEntity());
        }
    }

    XmlPath refusal(String action, MultivaluedMap<String, String> params) {
        try (Response response = handler.handle(action, params, REGION)) {
            assertTrue(response.getStatus() >= 400, action + " answered " + response.getStatus());
            return XmlPath.from((String) response.getEntity());
        }
    }

    void assertRefused(String action, MultivaluedMap<String, String> params, String code, String message) {
        XmlPath refusal = refusal(action, params);
        assertEquals(code + ": " + message, value(refusal, "Code") + ": " + value(refusal, "Message"));
    }

    /** The first element of that name. */
    static String value(XmlPath answer, String name) {
        return answer.getString("**.find { it.name() == '" + name + "' }");
    }

    static List<String> values(XmlPath answer, String name) {
        return answer.getList("**.findAll { it.name() == '" + name + "' }", String.class);
    }

    /** The parameters of a request on {@link #SET}. */
    static MultivaluedMap<String, String> params(String... more) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("StackSetName", SET);
        for (int i = 0; i < more.length; i += 2) {
            params.putSingle(more[i], more[i + 1]);
        }
        return params;
    }

    /** As {@link #params}, of its instance in {@link #ACCOUNT} and {@link #REGION}. */
    static MultivaluedMap<String, String> instances(String... more) {
        MultivaluedMap<String, String> params = params(more);
        params.putIfAbsent("Accounts.member.1", List.of(ACCOUNT));
        params.putIfAbsent("Regions.member.1", List.of(REGION));
        return params;
    }
}
