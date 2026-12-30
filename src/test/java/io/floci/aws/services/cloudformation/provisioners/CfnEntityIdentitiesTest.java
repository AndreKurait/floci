package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.configservice.model.ConfigRule;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisStream;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Queue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A resource whose delete failed stays in the stack, and a retry of that delete must not remove what somebody made
 * under the same name in between. Each type whose physical id is only a name answers with what it can tell the entity
 * by, and the resource keeps it from the failure.
 */
class CfnEntityIdentitiesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final Services services = new Services(mock(S3Service.class), mock(SqsService.class),
            mock(SnsService.class), mock(DynamoDbTableAccess.class), mock(CloudWatchLogsService.class),
            mock(KinesisService.class), mock(CfnIam.class), mock(AwsConfigService.class),
            mock(EventBridgeService.class));
    private final CfnEntityIdentities identities = identitiesOver(services);

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRetriedDeleteLeavesWhatWasMadeUnderTheNameSince(Kind kind) {
        kind.exists(services, 1);
        StackResource resource = failedDelete(kind.type, kind.physicalId);
        identities.record(resource, REGION, ACCOUNT);

        kind.exists(services, 2);
        Optional<String> reason = identities.replacedSince(resource, REGION, ACCOUNT);

        assertTrue(reason.isPresent());
        assertTrue(reason.get().contains(kind.physicalId));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRetriedDeleteGoesOnWithTheEntityTheStackMade(Kind kind) {
        kind.exists(services, 1);
        StackResource resource = failedDelete(kind.type, kind.physicalId);
        identities.record(resource, REGION, ACCOUNT);

        kind.exists(services, 1);

        assertEquals(Optional.empty(), identities.replacedSince(resource, REGION, ACCOUNT));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRetriedDeleteGoesOnWhenTheEntityIsGone(Kind kind) {
        kind.exists(services, 1);
        StackResource resource = failedDelete(kind.type, kind.physicalId);
        identities.record(resource, REGION, ACCOUNT);

        kind.gone(services);

        assertEquals(Optional.empty(), identities.replacedSince(resource, REGION, ACCOUNT));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void nothingIsKeptForAnEntityThatIsAlreadyGone(Kind kind) {
        kind.gone(services);
        StackResource resource = failedDelete(kind.type, kind.physicalId);

        identities.record(resource, REGION, ACCOUNT);

        assertFalse(resource.getAttributes().containsKey(CfnEntityIdentities.IDENTITY_ATTR));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRetriedDeleteIsNotGoneOnWithAnEntityThatCannotBeReadToTellItApart(Kind kind) {
        kind.exists(services, 1);
        StackResource resource = failedDelete(kind.type, kind.physicalId);
        identities.record(resource, REGION, ACCOUNT);

        kind.unreadable(services);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> identities.replacedSince(resource, REGION, ACCOUNT));
        assertTrue(failure.getMessage().contains(kind.physicalId));
        assertTrue(failure.getMessage().contains("could not be read"));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void nothingIsKeptForAnEntityThatCannotBeReadAfterTheFailure(Kind kind) {
        kind.unreadable(services);
        StackResource resource = failedDelete(kind.type, kind.physicalId);

        assertDoesNotThrow(() -> identities.record(resource, REGION, ACCOUNT));

        assertFalse(resource.getAttributes().containsKey(CfnEntityIdentities.IDENTITY_ATTR));
    }

    @Test
    void whatAnEarlierFailureKeptIsNotReplacedByALaterOne() {
        Kind.S3_BUCKET.exists(services, 1);
        StackResource resource = failedDelete(Kind.S3_BUCKET.type, Kind.S3_BUCKET.physicalId);
        identities.record(resource, REGION, ACCOUNT);

        Kind.S3_BUCKET.exists(services, 2);
        identities.record(resource, REGION, ACCOUNT);

        assertEquals(Instant.EPOCH.plusSeconds(1).toString(),
                resource.getAttributes().get(CfnEntityIdentities.IDENTITY_ATTR));
    }

    @Test
    void whatWasKeptForAnotherPhysicalIdTellsNothingOfTheOneTheResourceHasNow() {
        Kind.S3_BUCKET.exists(services, 1);
        StackResource resource = failedDelete(Kind.S3_BUCKET.type, Kind.S3_BUCKET.physicalId);
        identities.record(resource, REGION, ACCOUNT);

        resource.setPhysicalId("the-bucket-after-an-update");
        Kind.S3_BUCKET.exists(services, 2, resource.getPhysicalId());

        assertEquals(Optional.empty(), identities.replacedSince(resource, REGION, ACCOUNT));
        identities.record(resource, REGION, ACCOUNT);
        assertEquals(Instant.EPOCH.plusSeconds(2).toString(),
                resource.getAttributes().get(CfnEntityIdentities.IDENTITY_ATTR));
        assertEquals(resource.getPhysicalId(), resource.getAttributes().get(CfnEntityIdentities.IDENTITY_OF_ATTR));
    }

    @Test
    void anEntityIsOnlyToldApartForAResourceWhoseDeleteFailed() {
        Kind.S3_BUCKET.exists(services, 1);
        StackResource resource = failedDelete(Kind.S3_BUCKET.type, Kind.S3_BUCKET.physicalId);
        identities.record(resource, REGION, ACCOUNT);
        Kind.S3_BUCKET.exists(services, 2);

        resource.setStatus("CREATE_COMPLETE");

        assertEquals(Optional.empty(), identities.replacedSince(resource, REGION, ACCOUNT));
    }

    @Test
    void aResourceThatKeptNothingIsDeletedOnARetryAsBefore() {
        Kind.S3_BUCKET.exists(services, 2);
        StackResource resource = failedDelete(Kind.S3_BUCKET.type, Kind.S3_BUCKET.physicalId);

        assertEquals(Optional.empty(), identities.replacedSince(resource, REGION, ACCOUNT));
    }

    @Test
    void aTypeThatCannotTellEntitiesApartKeepsNothingAndIsDeletedAsBefore() {
        StackResource resource = failedDelete("AWS::Lambda::Function", "the-function");

        identities.record(resource, REGION, ACCOUNT);

        assertFalse(resource.getAttributes().containsKey(CfnEntityIdentities.IDENTITY_ATTR));
        assertEquals(Optional.empty(), identities.replacedSince(resource, REGION, ACCOUNT));
    }

    @Test
    void withoutReadersNothingIsKept() {
        Kind.S3_BUCKET.exists(services, 1);
        StackResource resource = failedDelete(Kind.S3_BUCKET.type, Kind.S3_BUCKET.physicalId);

        CfnEntityIdentities.none().record(resource, REGION, ACCOUNT);

        assertFalse(resource.getAttributes().containsKey(CfnEntityIdentities.IDENTITY_ATTR));
    }

    private static CfnEntityIdentities identitiesOver(Services services) {
        DynamoDbFacade dynamoDb = mock(DynamoDbFacade.class);
        when(dynamoDb.tables()).thenReturn(services.tables());
        return new CfnEntityIdentities(services.s3(), services.sqs(), services.sns(), dynamoDb, services.logs(),
                services.kinesis(), services.iam(), services.config(), services.eventBridge());
    }

    private static StackResource failedDelete(String type, String physicalId) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Thing");
        resource.setResourceType(type);
        resource.setPhysicalId(physicalId);
        resource.setStatus("DELETE_FAILED");
        return resource;
    }

    private record Services(S3Service s3, SqsService sqs, SnsService sns, DynamoDbTableAccess tables,
                            CloudWatchLogsService logs, KinesisService kinesis, CfnIam iam, AwsConfigService config,
                            EventBridgeService eventBridge) { }

    /** A type whose physical id is only a name, with what it takes to make its entity exist, as the n-th one made. */
    private enum Kind {
        S3_BUCKET("AWS::S3::Bucket", "the-bucket") {
            @Override
            void exists(Services s, int generation, String name) {
                Bucket bucket = new Bucket(name);
                bucket.setCreationDate(Instant.EPOCH.plusSeconds(generation));
                when(s.s3().listBuckets()).thenReturn(List.of(bucket));
            }

            @Override
            void gone(Services s) {
                when(s.s3().listBuckets()).thenReturn(List.of());
            }

            @Override
            void unreadable(Services s) {
                when(s.s3().listBuckets()).thenThrow(new IllegalStateException("store unavailable"));
            }
        },
        SQS_QUEUE("AWS::SQS::Queue", "http://localhost/" + ACCOUNT + "/the-queue") {
            @Override
            void exists(Services s, int generation, String name) {
                Queue queue = new Queue("the-queue", name);
                queue.setAccountId(ACCOUNT);
                queue.setCreatedTimestamp(Instant.EPOCH.plusSeconds(generation));
                when(s.sqs().listQueues("the-queue", REGION)).thenReturn(List.of(queue));
            }

            @Override
            void gone(Services s) {
                when(s.sqs().listQueues("the-queue", REGION)).thenReturn(List.of());
            }

            @Override
            void unreadable(Services s) {
                when(s.sqs().listQueues("the-queue", REGION)).thenThrow(new IllegalStateException("store unavailable"));
            }
        },
        SNS_TOPIC("AWS::SNS::Topic", "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":the-topic") {
            @Override
            void exists(Services s, int generation, String name) {
                when(s.sns().readTopicForDrift(name, REGION, ACCOUNT)).thenReturn(new SnsService.DriftTopic(
                        name, "the-topic", Instant.EPOCH.plusSeconds(generation), Map.of(), Map.of(), false));
            }

            @Override
            void gone(Services s) {
                when(s.sns().readTopicForDrift(physicalId, REGION, ACCOUNT)).thenReturn(new SnsService.DriftTopic(
                        physicalId, "the-topic", Instant.EPOCH, Map.of(), Map.of(), true));
            }

            @Override
            void unreadable(Services s) {
                when(s.sns().readTopicForDrift(physicalId, REGION, ACCOUNT))
                        .thenThrow(new IllegalStateException("store unavailable"));
            }
        },
        DYNAMODB_TABLE("AWS::DynamoDB::Table", "the-table") {
            @Override
            void exists(Services s, int generation, String name) {
                TableDefinition table = new TableDefinition();
                table.setTableName(name);
                table.setCreationDateTime(Instant.EPOCH.plusSeconds(generation));
                when(s.tables().describeTable(new Scope(ACCOUNT, REGION), name)).thenReturn(table);
            }

            @Override
            void gone(Services s) {
                when(s.tables().describeTable(new Scope(ACCOUNT, REGION), physicalId))
                        .thenThrow(new AwsException("ResourceNotFoundException", "Table not found", 400));
            }

            @Override
            void unreadable(Services s) {
                when(s.tables().describeTable(new Scope(ACCOUNT, REGION), physicalId))
                        .thenThrow(new AwsException("InternalFailure", "Store unavailable", 500));
            }
        },
        DYNAMODB_GLOBAL_TABLE("AWS::DynamoDB::GlobalTable", "the-global-table") {
            @Override
            void exists(Services s, int generation, String name) {
                TableDefinition table = new TableDefinition();
                table.setTableName(name);
                table.setCreationDateTime(Instant.EPOCH.plusSeconds(generation));
                when(s.tables().describeTable(new Scope(ACCOUNT, REGION), name)).thenReturn(table);
            }

            @Override
            void gone(Services s) {
                when(s.tables().describeTable(new Scope(ACCOUNT, REGION), physicalId))
                        .thenThrow(new AwsException("ResourceNotFoundException", "Table not found", 400));
            }

            @Override
            void unreadable(Services s) {
                when(s.tables().describeTable(new Scope(ACCOUNT, REGION), physicalId))
                        .thenThrow(new AwsException("InternalFailure", "Store unavailable", 500));
            }
        },
        LOG_GROUP("AWS::Logs::LogGroup", "/the/group") {
            @Override
            void exists(Services s, int generation, String name) {
                LogGroup group = new LogGroup();
                group.setLogGroupName(name);
                group.setCreatedTime(1_000L * generation);
                when(s.logs().describeLogGroups(name, REGION)).thenReturn(List.of(group));
            }

            @Override
            void gone(Services s) {
                when(s.logs().describeLogGroups(physicalId, REGION)).thenReturn(List.of());
            }

            @Override
            void unreadable(Services s) {
                when(s.logs().describeLogGroups(physicalId, REGION))
                        .thenThrow(new IllegalStateException("store unavailable"));
            }
        },
        KINESIS_STREAM("AWS::Kinesis::Stream", "the-stream") {
            @Override
            void exists(Services s, int generation, String name) {
                KinesisStream stream = new KinesisStream(name,
                        "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/" + name);
                stream.setStreamCreationTimestamp(Instant.EPOCH.plusSeconds(generation));
                when(s.kinesis().describeStreamForAccount(ACCOUNT, name, REGION)).thenReturn(stream);
            }

            @Override
            void gone(Services s) {
                when(s.kinesis().describeStreamForAccount(ACCOUNT, physicalId, REGION))
                        .thenThrow(new AwsException("ResourceNotFoundException", "Stream not found", 400));
            }

            @Override
            void unreadable(Services s) {
                when(s.kinesis().describeStreamForAccount(ACCOUNT, physicalId, REGION))
                        .thenThrow(new AwsException("InternalFailure", "Store unavailable", 500));
            }
        },
        IAM_ROLE("AWS::IAM::Role", "the-role") {
            @Override
            void exists(Services s, int generation, String name) {
                String arn = "arn:aws:iam::" + ACCOUNT + ":role/" + name;
                IamRole role = new IamRole("AROA" + generation, name, "/", arn, "{}");
                when(s.iam().getRole(name)).thenReturn(role);
            }

            @Override
            void gone(Services s) {
                when(s.iam().getRole(physicalId)).thenThrow(new AwsException("NoSuchEntity", "No such role", 404));
            }

            @Override
            void unreadable(Services s) {
                when(s.iam().getRole(physicalId))
                        .thenThrow(new AwsException("ServiceFailure", "Store unavailable", 500));
            }
        },
        IAM_MANAGED_POLICY("AWS::IAM::ManagedPolicy", "arn:aws:iam::" + ACCOUNT + ":policy/the-policy") {
            @Override
            void exists(Services s, int generation, String name) {
                when(s.iam().getPolicy(name)).thenReturn(
                        new IamPolicy("ANPA" + generation, "the-policy", "/", name, null, "{}", Instant.EPOCH));
            }

            @Override
            void gone(Services s) {
                when(s.iam().getPolicy(physicalId)).thenThrow(new AwsException("NoSuchEntity", "No such policy", 404));
            }

            @Override
            void unreadable(Services s) {
                when(s.iam().getPolicy(physicalId))
                        .thenThrow(new AwsException("ServiceFailure", "Store unavailable", 500));
            }
        },
        CONFIG_RULE("AWS::Config::ConfigRule", "the-rule") {
            @Override
            void exists(Services s, int generation, String name) {
                ConfigRule rule = new ConfigRule(name, null, "config-rule-" + generation, null, null, null, null, null,
                        "ACTIVE", null, List.of());
                when(s.config().describeConfigRules(REGION, List.of(name))).thenReturn(List.of(rule));
            }

            @Override
            void gone(Services s) {
                when(s.config().describeConfigRules(REGION, List.of(physicalId)))
                        .thenThrow(new AwsException("NoSuchConfigRuleException", "No such rule", 400));
            }

            @Override
            void unreadable(Services s) {
                when(s.config().describeConfigRules(REGION, List.of(physicalId)))
                        .thenThrow(new IllegalStateException("store unavailable"));
            }
        },
        EVENTS_RULE("AWS::Events::Rule", "the-bus|the-rule") {
            @Override
            void exists(Services s, int generation, String name) {
                Rule rule = new Rule();
                rule.setCreatedAt(Instant.EPOCH.plusSeconds(generation));
                when(s.eventBridge().describeRule("the-rule", "the-bus", REGION)).thenReturn(rule);
            }

            @Override
            void gone(Services s) {
                when(s.eventBridge().describeRule("the-rule", "the-bus", REGION))
                        .thenThrow(new AwsException("ResourceNotFoundException", "Rule not found", 400));
            }

            @Override
            void unreadable(Services s) {
                when(s.eventBridge().describeRule("the-rule", "the-bus", REGION))
                        .thenThrow(new AwsException("InternalException", "Store unavailable", 500));
            }
        };

        final String type;
        final String physicalId;

        Kind(String type, String physicalId) {
            this.type = type;
            this.physicalId = physicalId;
        }

        /** Makes {@code generation} the entity that now holds the name {@code name}. */
        abstract void exists(Services services, int generation, String name);

        /** Makes {@code generation} the entity that now holds the type's name. */
        void exists(Services services, int generation) {
            exists(services, generation, physicalId);
        }

        /** Makes nothing hold the name. */
        abstract void gone(Services services);

        /** Makes the service refuse to say what holds the name. */
        abstract void unreadable(Services services);
    }
}
