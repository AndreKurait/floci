package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.DynamoDbCreateCalls.onDemandCreate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A global table's policy is its stack-Region replica's, through the real template engine and with the properties as
 * the stack hands them over: every {@code Fn::If} outside another function already replaced by its chosen branch, and
 * any other intrinsic as written. An entry of {@code Replicas} the template chooses with {@code Fn::Select} is the
 * entry it selects, and that entry's policy document still resolves strictly.
 */
class DynamoDbGlobalTablePolicyCfnProvisionerTest {

    private static final String TABLE = "orders";
    private static final String REGION = "us-east-1";
    private static final String STATEMENT = "{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":%s},"
            + "\"Action\":\"dynamodb:DeleteItem\",\"Resource\":\"*\"}";
    private static final String DENY = "{\"Version\":\"2012-10-17\",\"Statement\":["
            + STATEMENT.formatted("\"arn:aws:iam::000000000000:root\"") + "]}";
    private static final String ROOT_BY_SUB = "{\"Fn::Sub\":\"arn:${AWS::Partition}:iam::${AWS::AccountId}:root\"}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService dynamoDbService;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        dynamoDbService = mock(DynamoDbService.class);
        provisioner = CfnProvisionerFixture.builder()
                .dynamoDb(dynamoDbService)
                .objectMapper(mapper)
                .build();
        TableDefinition table = new TableDefinition();
        table.setTableName(TABLE);
        table.setTableArn("arn:aws:dynamodb:us-east-1:000000000000:table/" + TABLE);
        when(onDemandCreate(dynamoDbService)).thenReturn(table);
        when(dynamoDbService.describeTable(TABLE, REGION)).thenReturn(table);
    }

    /** The stack-Region replica, with a policy whose principal is {@code principal}, as {@code chooser} writes it. */
    private static String replicas(String chooser, String principal) {
        String own = "{\"Region\":\"us-east-1\",\"ResourcePolicy\":{\"PolicyDocument\":{\"Version\":\"2012-10-17\","
                + "\"Statement\":[" + STATEMENT.formatted(principal) + "]}}}";
        return "{\"TableName\":\"orders\",\"BillingMode\":\"PAY_PER_REQUEST\",\"Replicas\":["
                + chooser.formatted(own) + ",{\"Region\":\"us-west-2\"}]}";
    }

    private static String selected(String principal) {
        return replicas("{\"Fn::Select\":[\"1\",[{\"Region\":\"eu-west-1\"},%s]]}", principal);
    }

    /** Provisions as the stack does: the engine leaves out AWS::NoValue and takes each Fn::If's branch first. */
    private StackResource provision(String properties) throws Exception {
        CloudFormationTemplateEngine engine = CfnProvisionerFixture.engine(mapper, REGION, Map.of("Locked", true));
        return provisioner.provision("Orders", "AWS::DynamoDB::GlobalTable",
                engine.omitNoValue(mapper.readTree(properties)), engine, REGION, "000000000000", "my-stack");
    }

    @Test
    void aReplicaEntryChosenByFnSelectAttachesThePolicyOfTheEntryItSelects() throws Exception {
        StackResource resource = provision(selected(ROOT_BY_SUB));

        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        verify(dynamoDbService).putResourcePolicy(TABLE, DENY, REGION);
    }

    /** The selected entry's members are still as written, so a document that does not resolve fails the table. */
    @Test
    void aReplicaEntryChosenByFnSelectStillResolvesItsPolicyDocumentStrictly() throws Exception {
        StackResource resource = provision(selected("{\"Ref\":\"Missing\"}"));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("unresolved CloudFormation intrinsics: Ref Missing"),
                resource.getStatusReason());
        verify(dynamoDbService, never()).putResourcePolicy(anyString(), anyString(), anyString());
    }

    /** Fn::If per replica reaches the provisioner as the branch it chooses, so its policy is attached as written. */
    @Test
    void aReplicaEntryChosenByFnIfAttachesThePolicyOfTheBranchItChooses() throws Exception {
        StackResource resource = provision(replicas("{\"Fn::If\":[\"Locked\",%s,{\"Region\":\"us-east-1\"}]}",
                ROOT_BY_SUB));

        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource.getStatusReason());
        verify(dynamoDbService).putResourcePolicy(TABLE, DENY, REGION);
    }
}
