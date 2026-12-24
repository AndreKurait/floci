package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnDeletes;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Queue;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A resource whose delete failed stays in the stack, and a retry of that delete must not remove
 * what somebody made under the same name in between. Each type whose physical id is only a name
 * answers with what it can tell the entity by, and the dispatcher keeps it from the failure.
 */
class CloudFormationDeleteIdentityTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final Services services = new Services(mock(S3Service.class), mock(SqsService.class),
            mock(SnsService.class), mock(DynamoDbService.class), mock(CloudWatchLogsService.class),
            mock(IamService.class));
    private final CfnResourceDispatcher dispatcher = CfnProvisionerFixture.builder()
            .s3(services.s3())
            .sqs(services.sqs())
            .sns(services.sns())
            .dynamoDb(services.dynamoDb())
            .logs(services.logs())
            .iam(services.iam())
            .build();

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRetriedDeleteLeavesWhatWasMadeUnderTheNameSince(Kind kind) {
        kind.exists(services, 1);
        StackResource resource = failedDelete(kind);
        dispatcher.recordIdentity(resource, REGION, ACCOUNT);

        kind.exists(services, 2);
        Optional<String> reason = dispatcher.replacedSinceDeleteFailed(resource, REGION, ACCOUNT);

        assertTrue(reason.isPresent());
        assertTrue(reason.get().contains(kind.physicalId));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRetriedDeleteGoesOnWithTheEntityTheStackMade(Kind kind) {
        kind.exists(services, 1);
        StackResource resource = failedDelete(kind);
        dispatcher.recordIdentity(resource, REGION, ACCOUNT);

        kind.exists(services, 1);

        assertEquals(Optional.empty(), dispatcher.replacedSinceDeleteFailed(resource, REGION, ACCOUNT));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRetriedDeleteGoesOnWhenTheEntityIsGone(Kind kind) {
        kind.exists(services, 1);
        StackResource resource = failedDelete(kind);
        dispatcher.recordIdentity(resource, REGION, ACCOUNT);

        kind.gone(services);

        assertEquals(Optional.empty(), dispatcher.replacedSinceDeleteFailed(resource, REGION, ACCOUNT));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void nothingIsKeptForAnEntityThatIsAlreadyGone(Kind kind) {
        kind.gone(services);
        StackResource resource = failedDelete(kind);

        dispatcher.recordIdentity(resource, REGION, ACCOUNT);

        assertFalse(resource.getAttributes().containsKey(CfnDeletes.IDENTITY_ATTR));
    }

    private static StackResource failedDelete(Kind kind) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Thing");
        resource.setResourceType(kind.type);
        resource.setPhysicalId(kind.physicalId);
        resource.setStatus("DELETE_FAILED");
        return resource;
    }

    private record Services(S3Service s3, SqsService sqs, SnsService sns, DynamoDbService dynamoDb,
                            CloudWatchLogsService logs, IamService iam) { }

    /** A type whose physical id is only a name, with what it takes to make its entity exist, as the n-th one made. */
    private enum Kind {
        S3_BUCKET("AWS::S3::Bucket", "the-bucket") {
            @Override
            void exists(Services s, int generation) {
                Bucket bucket = new Bucket(physicalId);
                bucket.setCreationDate(Instant.EPOCH.plusSeconds(generation));
                when(s.s3().listBuckets()).thenReturn(List.of(bucket));
            }

            @Override
            void gone(Services s) {
                when(s.s3().listBuckets()).thenReturn(List.of());
            }
        },
        SQS_QUEUE("AWS::SQS::Queue", "http://localhost:4566/" + ACCOUNT + "/the-queue") {
            @Override
            void exists(Services s, int generation) {
                Queue queue = new Queue("the-queue", physicalId);
                queue.setAccountId(ACCOUNT);
                queue.setCreatedTimestamp(Instant.EPOCH.plusSeconds(generation));
                when(s.sqs().listQueues("the-queue", REGION)).thenReturn(List.of(queue));
            }

            @Override
            void gone(Services s) {
                when(s.sqs().listQueues("the-queue", REGION)).thenReturn(List.of());
            }
        },
        SNS_TOPIC("AWS::SNS::Topic", "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":the-topic") {
            @Override
            void exists(Services s, int generation) {
                when(s.sns().readTopicForDrift(physicalId, REGION, ACCOUNT)).thenReturn(new SnsService.DriftTopic(
                        physicalId, "the-topic", Instant.EPOCH.plusSeconds(generation), Map.of(), Map.of(), false));
            }

            @Override
            void gone(Services s) {
                when(s.sns().readTopicForDrift(physicalId, REGION, ACCOUNT)).thenReturn(new SnsService.DriftTopic(
                        physicalId, "the-topic", Instant.EPOCH, Map.of(), Map.of(), true));
            }
        },
        DYNAMODB_TABLE("AWS::DynamoDB::Table", "the-table") {
            @Override
            void exists(Services s, int generation) {
                TableDefinition table = new TableDefinition();
                table.setTableName(physicalId);
                table.setCreationDateTime(Instant.EPOCH.plusSeconds(generation));
                when(s.dynamoDb().describeTable(physicalId, REGION)).thenReturn(table);
            }

            @Override
            void gone(Services s) {
                when(s.dynamoDb().describeTable(physicalId, REGION))
                        .thenThrow(new AwsException("ResourceNotFoundException", "Table not found", 400));
            }
        },
        DYNAMODB_GLOBAL_TABLE("AWS::DynamoDB::GlobalTable", "the-global-table") {
            @Override
            void exists(Services s, int generation) {
                TableDefinition table = new TableDefinition();
                table.setTableName(physicalId);
                table.setCreationDateTime(Instant.EPOCH.plusSeconds(generation));
                when(s.dynamoDb().describeTable(physicalId, REGION)).thenReturn(table);
            }

            @Override
            void gone(Services s) {
                when(s.dynamoDb().describeTable(physicalId, REGION))
                        .thenThrow(new AwsException("ResourceNotFoundException", "Table not found", 400));
            }
        },
        LOG_GROUP("AWS::Logs::LogGroup", "/the/group") {
            @Override
            void exists(Services s, int generation) {
                LogGroup group = new LogGroup();
                group.setLogGroupName(physicalId);
                group.setCreatedTime(1_000L * generation);
                when(s.logs().describeLogGroups(physicalId, REGION)).thenReturn(List.of(group));
            }

            @Override
            void gone(Services s) {
                when(s.logs().describeLogGroups(physicalId, REGION)).thenReturn(List.of());
            }
        },
        IAM_ROLE("AWS::IAM::Role", "the-role") {
            @Override
            void exists(Services s, int generation) {
                String arn = "arn:aws:iam::" + ACCOUNT + ":role/" + physicalId;
                IamRole role = new IamRole("AROA" + generation, physicalId, "/", arn, "{}");
                when(s.iam().getRole(physicalId)).thenReturn(role);
            }

            @Override
            void gone(Services s) {
                when(s.iam().getRole(physicalId)).thenThrow(new AwsException("NoSuchEntity", "No such role", 404));
            }
        },
        IAM_MANAGED_POLICY("AWS::IAM::ManagedPolicy", "arn:aws:iam::" + ACCOUNT + ":policy/the-policy") {
            @Override
            void exists(Services s, int generation) {
                when(s.iam().getPolicy(physicalId)).thenReturn(
                        new IamPolicy("ANPA" + generation, "the-policy", "/", physicalId, null, "{}"));
            }

            @Override
            void gone(Services s) {
                when(s.iam().getPolicy(physicalId)).thenThrow(new AwsException("NoSuchEntity", "No such policy", 404));
            }
        };

        final String type;
        final String physicalId;

        Kind(String type, String physicalId) {
            this.type = type;
            this.physicalId = physicalId;
        }

        /** Makes {@code generation} the entity that now holds the name. */
        abstract void exists(Services services, int generation);

        /** Makes nothing hold the name. */
        abstract void gone(Services services);
    }
}
