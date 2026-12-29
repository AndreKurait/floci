package io.floci.aws.services.sagemaker;

import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;
import java.util.stream.Stream;

@ApplicationScoped
public class SageMakerJsonHandler {
    private final SageMakerService service;
    private final SageMakerDomainService domainService;
    private final SageMakerNotebookService notebooks;
    private final SageMakerModelPackageGroupService groups;
    private final SageMakerAsyncInference asyncInference;
    private final SageMakerKeyAccess keys;

    @Inject
    public SageMakerJsonHandler(SageMakerService service, SageMakerDomainService domainService,
                                SageMakerNotebookService notebooks, SageMakerModelPackageGroupService groups,
                                SageMakerAsyncInference asyncInference, SageMakerKeyAccess keys) {
        this.service = service;
        this.domainService = domainService;
        this.notebooks = notebooks;
        this.groups = groups;
        this.asyncInference = asyncInference;
        this.keys = keys;
    }

    public Response handle(String action, JsonNode request, String region, Caller caller) {
        Object entity = switch (action) {
            case "CreateModel" -> service.createModel(request, region);
            case "DescribeModel" -> service.describeModel(request, region);
            case "DeleteModel" -> service.deleteModel(request, region);
            case "ListModels" -> service.listModels(request, region);
            case "CreateEndpointConfig" -> service.createEndpointConfig(request, region);
            case "DescribeEndpointConfig" -> service.describeEndpointConfig(request, region);
            case "DeleteEndpointConfig" -> service.deleteEndpointConfig(request, region);
            case "ListEndpointConfigs" -> service.listEndpointConfigs(request, region);
            case "CreateEndpoint" -> started(service.createEndpoint(request, region, keys.by(caller, action)),
                    request, region);
            case "DescribeEndpoint" -> service.describeEndpoint(request, region);
            case "DeleteEndpoint" -> service.deleteEndpoint(request, region);
            case "ListEndpoints" -> service.listEndpoints(request, region);
            case "UpdateEndpoint" -> started(service.updateEndpoint(request, region, keys.by(caller, action)),
                    request, region);
            case "CreateTrainingJob" -> service.createTrainingJob(request, region,
                    keys.ofTrainingJob(caller, SageMakerService.text(request, "RoleArn")));
            case "DescribeTrainingJob" -> service.describeTrainingJob(request, region);
            case "ListTrainingJobs" -> service.listTrainingJobs(request, region);
            case "StopTrainingJob" -> service.stopTrainingJob(request, region);
            case "CreateDomain" -> domainService.createDomain(request, region, keys.by(caller, action));
            case "DescribeDomain" -> domainService.describeDomain(request, region);
            case "ListDomains" -> domainService.listDomains(request, region);
            case "UpdateDomain" -> domainService.updateDomain(request, region);
            case "DeleteDomain" -> domainService.deleteDomain(request, region);
            case "CreateUserProfile" -> domainService.createUserProfile(request, region);
            case "DescribeUserProfile" -> domainService.describeUserProfile(request, region);
            case "ListUserProfiles" -> domainService.listUserProfiles(request, region);
            case "UpdateUserProfile" -> domainService.updateUserProfile(request, region);
            case "DeleteUserProfile" -> domainService.deleteUserProfile(request, region);
            case "CreateNotebookInstance" -> notebooks.createNotebookInstance(request, region, caller);
            case "DescribeNotebookInstance" -> notebooks.describeNotebookInstance(request, region);
            case "UpdateNotebookInstance" -> notebooks.updateNotebookInstance(request, region);
            case "StartNotebookInstance" -> notebooks.startNotebookInstance(request, region, caller);
            case "StopNotebookInstance" -> notebooks.stopNotebookInstance(request, region);
            case "DeleteNotebookInstance" -> notebooks.deleteNotebookInstance(request, region, caller);
            case "ListNotebookInstances" -> notebooks.listNotebookInstances(request, region);
            case "CreateNotebookInstanceLifecycleConfig" -> notebooks.createLifecycleConfig(request, region);
            case "DescribeNotebookInstanceLifecycleConfig" -> notebooks.describeLifecycleConfig(request, region);
            case "UpdateNotebookInstanceLifecycleConfig" -> notebooks.updateLifecycleConfig(request, region);
            case "DeleteNotebookInstanceLifecycleConfig" -> notebooks.deleteLifecycleConfig(request, region);
            case "ListNotebookInstanceLifecycleConfigs" -> notebooks.listLifecycleConfigs(request, region);
            case "CreateCodeRepository" -> notebooks.createCodeRepository(request, region);
            case "DescribeCodeRepository" -> notebooks.describeCodeRepository(request, region);
            case "UpdateCodeRepository" -> notebooks.updateCodeRepository(request, region);
            case "DeleteCodeRepository" -> notebooks.deleteCodeRepository(request, region);
            case "ListCodeRepositories" -> notebooks.listCodeRepositories(request, region);
            case "CreateModelPackageGroup" -> groups.createGroup(request, region);
            case "DescribeModelPackageGroup" -> groups.describeGroup(request, region);
            case "ListModelPackageGroups" -> groups.listGroups(request, region);
            case "DeleteModelPackageGroup" -> groups.deleteGroup(request, region);
            case "PutModelPackageGroupPolicy" -> groups.putPolicy(request, region);
            case "GetModelPackageGroupPolicy" -> groups.getPolicy(request, region);
            case "DeleteModelPackageGroupPolicy" -> groups.deletePolicy(request, region);
            case "AddTags" -> named(request).map(kept -> kept.addTags(request, region))
                    .orElseGet(() -> inDomain(request) ? domainService.addTags(request, region)
                            : service.addTags(request));
            case "ListTags" -> named(request).map(kept -> kept.listTags(request, region))
                    .orElseGet(() -> inDomain(request) ? domainService.listTags(request, region)
                            : service.listTags(request));
            case "DeleteTags" -> named(request).map(kept -> kept.deleteTags(request, region))
                    .orElseGet(() -> inDomain(request) ? domainService.deleteTags(request, region)
                            : service.deleteTags(request));
            default -> throw SageMakerService.validation("Action " + action + " is not supported");
        };
        return Response.ok(entity).build();
    }

    /** The service of the named resources, if one of them keeps what a tag request names. */
    private Optional<SageMakerNamedResourceService> named(JsonNode request) {
        String arn = SageMakerService.text(request, "ResourceArn");
        return Stream.<SageMakerNamedResourceService>of(notebooks, groups).filter(kept -> kept.supportsArn(arn))
                .findFirst();
    }

    private boolean inDomain(JsonNode request) {
        return domainService.supportsArn(SageMakerService.text(request, "ResourceArn"));
    }

    private ObjectNode started(ObjectNode answer, JsonNode request, String region) {
        asyncInference.sendTestNotifications(region, SageMakerService.text(request, "EndpointName"));
        return answer;
    }
}
