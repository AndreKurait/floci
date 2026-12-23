package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchJobQueueSettingsTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }

    private void assertRefusedActions(String text) {
        AwsException e = assertThrows(AwsException.class,
                () -> BatchJobQueueSettings.jobStateTimeLimitActions(json(text)));
        assertEquals("ClientException", e.getErrorCode());
    }

    private void assertRefusedOrder(String text) {
        AwsException e = assertThrows(AwsException.class,
                () -> BatchJobQueueSettings.serviceEnvironmentOrder(json(text)));
        assertEquals("ClientException", e.getErrorCode());
    }

    @Test
    void timeLimitActionsAreKeptWithAllFourMembers() {
        List<Map<String, Object>> actions = BatchJobQueueSettings.jobStateTimeLimitActions(json(
                "[{\"action\":\"TERMINATE\",\"maxTimeSeconds\":86400,\"reason\":\"too long\","
                        + "\"state\":\"RUNNABLE\"}]"));

        assertEquals(1, actions.size());
        assertEquals("TERMINATE", actions.get(0).get("action"));
        assertEquals(86400, actions.get(0).get("maxTimeSeconds"));
        assertEquals("too long", actions.get(0).get("reason"));
        assertEquals("RUNNABLE", actions.get(0).get("state"));
    }

    @Test
    void aTimeLimitInAStringIsReadAsANumber() {
        List<Map<String, Object>> actions = BatchJobQueueSettings.jobStateTimeLimitActions(json(
                "[{\"action\":\"CANCEL\",\"maxTimeSeconds\":\"600\",\"reason\":\"r\",\"state\":\"RUNNABLE\"}]"));

        assertEquals(600, actions.get(0).get("maxTimeSeconds"));
    }

    @Test
    void anAbsentOrNullListIsEmpty() {
        assertTrue(BatchJobQueueSettings.jobStateTimeLimitActions(json("null")).isEmpty());
        assertTrue(BatchJobQueueSettings.jobStateTimeLimitActions(null).isEmpty());
        assertTrue(BatchJobQueueSettings.serviceEnvironmentOrder(json("[]")).isEmpty());
    }

    @Test
    void anActionOutsideCancelAndTerminateIsRefused() {
        assertRefusedActions("[{\"action\":\"PAUSE\",\"maxTimeSeconds\":900,\"reason\":\"r\",\"state\":\"RUNNABLE\"}]");
        assertRefusedActions("[{\"maxTimeSeconds\":900,\"reason\":\"r\",\"state\":\"RUNNABLE\"}]");
    }

    @Test
    void aStateOtherThanRunnableIsRefused() {
        assertRefusedActions("[{\"action\":\"CANCEL\",\"maxTimeSeconds\":900,\"reason\":\"r\",\"state\":\"RUNNING\"}]");
    }

    @Test
    void aTimeLimitOutsideTenMinutesAndADayIsRefused() {
        assertRefusedActions("[{\"action\":\"CANCEL\",\"maxTimeSeconds\":599,\"reason\":\"r\",\"state\":\"RUNNABLE\"}]");
        assertRefusedActions("[{\"action\":\"CANCEL\",\"maxTimeSeconds\":86401,\"reason\":\"r\",\"state\":\"RUNNABLE\"}]");
        assertRefusedActions("[{\"action\":\"CANCEL\",\"reason\":\"r\",\"state\":\"RUNNABLE\"}]");
    }

    @Test
    void aBlankReasonIsRefused() {
        assertRefusedActions("[{\"action\":\"CANCEL\",\"maxTimeSeconds\":900,\"reason\":\" \",\"state\":\"RUNNABLE\"}]");
        assertRefusedActions("[{\"action\":\"CANCEL\",\"maxTimeSeconds\":900,\"state\":\"RUNNABLE\"}]");
    }

    @Test
    void aListThatIsNotAListIsRefused() {
        assertRefusedActions("{\"action\":\"CANCEL\"}");
        assertRefusedOrder("\"se-1\"");
    }

    @Test
    void serviceEnvironmentsAreKeptWithTheirOrder() {
        List<Map<String, Object>> orders = BatchJobQueueSettings.serviceEnvironmentOrder(json(
                "[{\"order\":1,\"serviceEnvironment\":\"se-1\"},{\"order\":\"2\",\"serviceEnvironment\":\"se-2\"}]"));

        assertEquals(2, orders.size());
        assertEquals(1, orders.get(0).get("order"));
        assertEquals("se-1", orders.get(0).get("serviceEnvironment"));
        assertEquals(2, orders.get(1).get("order"));
    }

    @Test
    void aServiceEnvironmentWithoutANameOrAnOrderIsRefused() {
        assertRefusedOrder("[{\"order\":1}]");
        assertRefusedOrder("[{\"order\":1,\"serviceEnvironment\":\"\"}]");
        assertRefusedOrder("[{\"serviceEnvironment\":\"se-1\"}]");
        assertRefusedOrder("[{\"order\":\"first\",\"serviceEnvironment\":\"se-1\"}]");
    }
}
