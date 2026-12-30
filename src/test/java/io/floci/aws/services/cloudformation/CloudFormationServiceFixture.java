package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import tools.jackson.databind.ObjectMapper;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A real {@link CloudFormationService} over in-memory storage, and the steps that run a stack on it. */
public final class CloudFormationServiceFixture {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private CloudFormationServiceFixture() {
    }

    /** A service whose stacks are served by {@code provisioners} alone, through the real dispatcher and registry. */
    public static CloudFormationService create(CfnResourceProvisioner... provisioners) {
        return create(new CfnResourceDispatcher(JacksonConfig.jsonMapper(),
                new CloudFormationResourceRegistry(List.of(provisioners)), null, null,
                CfnResourceAccesses.unchecked()));
    }

    /**
     * As above, with the templates {@code s3} has for {@code TemplateURL}, publishing through {@code notifications},
     * which may be null.
     */
    static CloudFormationService create(S3Service s3, StackNotifications notifications,
            CfnResourceProvisioner... provisioners) {
        return create(new CfnResourceDispatcher(JacksonConfig.jsonMapper(),
                new CloudFormationResourceRegistry(List.of(provisioners)), null, null,
                CfnResourceAccesses.unchecked()), s3, Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT), null,
                mock(GetStackOutputRoleAuthorizer.class), 1, new WaitConditionSignals(), null, notifications);
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher) {
        return create(dispatcher, mock(S3Service.class), Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT));
    }

    /** A service whose templates read secrets and parameters through {@code reads}. */
    static CloudFormationService create(CfnResourceDispatcher dispatcher, CfnReadAccess reads) {
        return create(dispatcher, mock(S3Service.class), Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT), null,
                mock(GetStackOutputRoleAuthorizer.class), 1, new WaitConditionSignals(), reads, null);
    }

    /** A service that creates up to {@code maxConcurrentResources} of a stack's resources at once. */
    static CloudFormationService create(CfnResourceDispatcher dispatcher, int maxConcurrentResources,
            WaitConditionSignals waitConditionSignals) {
        return create(dispatcher, mock(S3Service.class), maxConcurrentResources, waitConditionSignals);
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service,
            int maxConcurrentResources, WaitConditionSignals waitConditionSignals) {
        return create(dispatcher, s3Service, Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT), null,
                mock(GetStackOutputRoleAuthorizer.class), maxConcurrentResources, waitConditionSignals);
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory) {
        return create(dispatcher, s3Service, clock, storageFactory, null);
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher) {
        return create(dispatcher, s3Service, clock, storageFactory, eventPublisher,
                mock(GetStackOutputRoleAuthorizer.class));
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher,
            GetStackOutputRoleAuthorizer stackOutputRoles) {
        return create(dispatcher, s3Service, clock, storageFactory, eventPublisher, stackOutputRoles, 1,
                new WaitConditionSignals());
    }

    private static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher,
            GetStackOutputRoleAuthorizer stackOutputRoles, int maxConcurrentResources,
            WaitConditionSignals waitConditionSignals) {
        return create(dispatcher, s3Service, clock, storageFactory, eventPublisher, stackOutputRoles,
                maxConcurrentResources, waitConditionSignals, null, null);
    }

    private static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher,
            GetStackOutputRoleAuthorizer stackOutputRoles, int maxConcurrentResources,
            WaitConditionSignals waitConditionSignals, CfnReadAccess reads, StackNotifications notifications) {
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().cloudformation().maxConcurrentResources()).thenReturn(maxConcurrentResources);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        return new CloudFormationService(dispatcher, CfnResourceAccesses.uncheckedDocuments(s3Service),
                mock(CfnReadAccess.class),
                stackOutputRoles, new CfnDynamicReferences(reads, objectMapper),
                objectMapper, config, regionResolver, clock, storageFactory, eventPublisher,
                waitConditionSignals, notifications);
    }

    /** Runs {@code template} as a change set of {@code type}, CREATE or UPDATE, and waits until the operation ends. */
    public static void deploy(CloudFormationService service, String stackName, String type, String template)
            throws Exception {
        String changeSet = "change-" + UUID.randomUUID();
        service.createChangeSet(stackName, changeSet, type, template, null, Map.of(), List.of(), Map.of(), REGION,
                ACCOUNT);
        service.executeChangeSet(stackName, changeSet, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
    }

    /** Has a resource of type AWS::Foo::Bar be what an image without a provisioner for {@code type} made of it. */
    static void stubAs(CloudFormationService service, String stackName, String logicalId, String type) {
        Stack stack = stack(service, stackName);
        stack.setTemplateBody(stack.getTemplateBody().replace("AWS::Foo::Bar", type));
        stack.getResources().get(logicalId).setResourceType(type);
    }

    /** Runs RollbackStack for a stack whose update failed without a rollback, and waits until it ends. */
    public static void rollBack(CloudFormationService service, String stackName) throws Exception {
        service.rollbackStack(stackName, false, REGION, null, null, null).done().get(30, TimeUnit.SECONDS);
    }

    public static Stack stack(CloudFormationService service, String stackName) {
        return service.describeStacks(stackName, REGION, ACCOUNT).getFirst();
    }

    /** The refusal of a logical id a stack does not have; {@code stack} is the name or id the request gave. */
    static String missingStackResourceMessage(String logicalId, String stack) {
        return "Resource " + logicalId + " does not exist for stack " + stack;
    }

    /** How DescribeStackResources and ListStackResources refuse a stack that does not exist. */
    static String stackResourcesMissingStackMessage(String stack) {
        return "Stack with id " + stack + " does not exist";
    }

    /** DescribeStackResource's refusal of a stack that does not exist; its sibling calls word it differently. */
    static String describeStackResourceMissingStackMessage(String stack) {
        return "Stack '" + stack + "' does not exist";
    }

    /** What the Query handler answers DescribeStackResource with. */
    static Response describeStackResource(CloudFormationService service, String stackName, String logicalId,
            String region) {
        return query(service, "DescribeStackResource",
                Map.of("StackName", stackName, "LogicalResourceId", logicalId), region);
    }

    /** What the Query handler answers {@code action} with. */
    static Response query(CloudFormationService service, String action, Map<String, String> params, String region) {
        return new CloudFormationQueryHandler(service, null, null, null, null)
                .handle(action, new MultivaluedHashMap<>(params), region);
    }

    /** What the Query handler refuses {@code action} with, whether it throws the refusal or answers it. */
    static AwsException refusal(CloudFormationService service, String action, Map<String, String> params,
            String region) throws Exception {
        try {
            Response answer = query(service, action, params, region);
            String body = answer.getEntity().toString();
            assertNotEquals(200, answer.getStatus(), action + " was not refused: " + body);
            Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(new InputSource(new StringReader(body))).getDocumentElement();
            return new AwsException(root.getElementsByTagName("Code").item(0).getTextContent(),
                    root.getElementsByTagName("Message").item(0).getTextContent(), answer.getStatus());
        } catch (AwsException e) {
            return e;
        }
    }
}
