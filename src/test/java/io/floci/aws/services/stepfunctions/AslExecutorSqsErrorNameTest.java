package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A task that SQS refuses fails with the error's short name, whether the refusal names it alone or by its shape ID. */
class AslExecutorSqsErrorNameTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @CsvSource({
            "aws-sdk:sqs:sendMessage, UnsupportedOperation, Sqs.UnsupportedOperationException",
            "aws-sdk:sqs:sendMessage, com.amazonaws.sqs#UnsupportedOperation, Sqs.UnsupportedOperationException",
            "aws-sdk:sqs:sendMessage, com.amazon.coral.service#SerializationException, Sqs.SerializationException",
            "sqs:sendMessage, QueueDoesNotExist, SQS.QueueDoesNotExist",
            "sqs:sendMessage, com.amazonaws.sqs#QueueDoesNotExist, SQS.QueueDoesNotExist"})
    void theTaskFailsWithTheShortName(String resource, String type, String error) throws Exception {
        assertEquals(error, failure(resource, new AwsErrorResponse(type, "refused")));
        assertEquals(error, failure(resource, mapper.createObjectNode().put("__type", type).put("message", "refused")));
    }

    private String failure(String resource, Object refusal) throws Exception {
        SqsJsonHandler sqs = mock(SqsJsonHandler.class);
        when(sqs.handleAsRole(anyString(), any(), anyString(), any()))
                .thenAnswer(call -> Response.status(400).entity(refusal).build());
        AslExecutor executor = AslExecutorFixture.builder().objectMapper(mapper).sqsJsonHandler(sqs).build();

        StateMachine stateMachine = new StateMachine();
        stateMachine.setName("queues");
        stateMachine.setStateMachineArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:queues");
        stateMachine.setDefinition("""
                {"StartAt":"Send","States":{"Send":{"Type":"Task","Resource":"arn:aws:states:::%s",
                 "Parameters":{"QueueUrl":"https://sqs.us-east-1.amazonaws.com/000000000000/q","MessageBody":"m"},"End":true}}}
                """.formatted(resource));
        Execution execution = new Execution();
        execution.setName("queues-execution");
        execution.setExecutionArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":execution:queues:queues-execution");
        execution.setStateMachineArn(stateMachine.getStateMachineArn());
        execution.setInput("{}");
        executor.executeSync(stateMachine, execution, new ArrayList<>(), (updated, events) -> { });
        assertEquals("FAILED", execution.getStatus());
        assertEquals("refused", execution.getCause());
        return execution.getError();
    }
}
