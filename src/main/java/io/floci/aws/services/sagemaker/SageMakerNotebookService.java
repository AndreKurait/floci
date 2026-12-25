package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.sagemaker.model.SageMakerNamedEntities.CodeRepository;
import io.floci.aws.services.sagemaker.model.SageMakerNamedEntities.NamedResource;
import io.floci.aws.services.sagemaker.model.SageMakerNamedEntities.NotebookInstance;
import io.floci.aws.services.sagemaker.model.SageMakerNamedEntities.NotebookLifecycleConfig;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * SageMaker's notebook instances with the lifecycle configurations and Git repositories they name. An instance is kept
 * with its settings and status and, in a VPC, its network interface; no Jupyter server runs behind it. Its calls take
 * effect at once, so a status such as {@code Pending} or {@code Stopping} is never seen.
 */
@ApplicationScoped
public class SageMakerNotebookService extends SageMakerNamedResourceService {

    static final String IN_SERVICE = "InService";
    static final String STOPPED = "Stopped";

    /** The settings a request gives under the name DescribeNotebookInstance answers them with. */
    private static final List<String> SETTINGS = List.of("InstanceType", "RoleArn", "IpAddressType", "VolumeSizeInGB",
            "AcceleratorTypes", "DefaultCodeRepository", "AdditionalCodeRepositories", "RootAccess",
            "PlatformIdentifier", "InstanceMetadataServiceConfiguration");
    /** Those only a create gives. */
    private static final List<String> FIXED_SETTINGS = List.of("SubnetId", "KmsKeyId", "DirectInternetAccess");
    /** What UpdateNotebookInstance takes away where the member is true. */
    private static final Map<String, String> TAKEN_AWAY = Map.of(
            "DisassociateLifecycleConfig", "NotebookInstanceLifecycleConfigName",
            "DisassociateAcceleratorTypes", "AcceleratorTypes",
            "DisassociateDefaultCodeRepository", "DefaultCodeRepository",
            "DisassociateAdditionalCodeRepositories", "AdditionalCodeRepositories");
    private static final String LIFECYCLE_CONFIG = "NotebookInstanceLifecycleConfigName";
    private static final String VOLUME_SIZE = "VolumeSizeInGB";
    private static final String CREATION_TIME = "CreationTime";

    private final SageMakerNamedResources<NotebookInstance> notebooks;
    private final SageMakerNamedResources<NotebookLifecycleConfig> lifecycleConfigs;
    private final SageMakerNamedResources<CodeRepository> repositories;
    private final SageMakerNotebookAccess access;
    private final Ec2Service ec2;
    private final ObjectMapper mapper;

    @Inject
    public SageMakerNotebookService(StorageFactory storage, SageMakerNotebookAccess access, Ec2Service ec2,
                                    RegionResolver regions, ObjectMapper mapper, Clock clock) {
        this(storage.create("sagemaker", "sagemaker-notebook-instances.json",
                        new TypeReference<Map<String, NotebookInstance>>() { }),
                storage.create("sagemaker", "sagemaker-notebook-lifecycle-configs.json",
                        new TypeReference<Map<String, NotebookLifecycleConfig>>() { }),
                storage.create("sagemaker", "sagemaker-code-repositories.json",
                        new TypeReference<Map<String, CodeRepository>>() { }),
                access, ec2, regions, mapper, clock);
    }

    SageMakerNotebookService(StorageBackend<String, NotebookInstance> notebooks,
                             StorageBackend<String, NotebookLifecycleConfig> lifecycleConfigs,
                             StorageBackend<String, CodeRepository> repositories, SageMakerNotebookAccess access,
                             Ec2Service ec2, RegionResolver regions, ObjectMapper mapper, Clock clock) {
        this.notebooks = new SageMakerNamedResources<>(notebooks, SageMakerResourceType.NOTEBOOK_INSTANCE,
                NotebookInstance.class, regions, mapper, clock);
        this.lifecycleConfigs = new SageMakerNamedResources<>(lifecycleConfigs,
                SageMakerResourceType.NOTEBOOK_INSTANCE_LIFECYCLE_CONFIG, NotebookLifecycleConfig.class, regions,
                mapper, clock);
        this.repositories = new SageMakerNamedResources<>(repositories, SageMakerResourceType.CODE_REPOSITORY,
                CodeRepository.class, regions, mapper, clock);
        this.access = access;
        this.ec2 = ec2;
        this.mapper = mapper;
    }

    @Override
    List<SageMakerNamedResources<?>> kept() {
        return List.of(notebooks, lifecycleConfigs, repositories);
    }

    /** Launches a notebook instance for {@code caller}, which needs the rights its network and key ask for too. */
    public synchronized ObjectNode createNotebookInstance(JsonNode request, String region, Caller caller) {
        SageMakerRequestShapes.check("CreateNotebookInstance", request);
        NotebookInstance notebook = notebooks.named(new NotebookInstance(), request, "NotebookInstanceName", region);
        if (notebooks.find(region, notebook.name).isPresent()) {
            throw SageMakerService.validation("Cannot create a duplicate Notebook Instance (" + notebook.arn + ")");
        }
        Map<String, Object> settings = notebook.settings;
        settings.putAll(Map.of("DirectInternetAccess", "Enabled", VOLUME_SIZE, 5, "RootAccess", "Enabled",
                "PlatformIdentifier", "notebook-al2023-v1", "IpAddressType", "ipv4"));
        Map<String, Object> given = SageMakerService.map(request);
        Stream.concat(SETTINGS.stream(), FIXED_SETTINGS.stream()).forEach(setting -> take(settings, setting, given,
                setting));
        take(settings, LIFECYCLE_CONFIG, given, "LifecycleConfigName");
        take(settings, "SecurityGroups", given, "SecurityGroupIds");
        String subnetId = text(settings, "SubnetId");
        if ("Disabled".equals(settings.get("DirectInternetAccess")) && subnetId == null) {
            throw SageMakerService.validation("DirectInternetAccess can be Disabled only with a SubnetId");
        }
        requireWhatItNames(settings, region);
        requireMayLaunch(caller, notebook, region, false);
        if (subnetId != null) {
            notebook.networkInterfaceId = createInterface(notebook, subnetId, region);
        }
        notebook.status = IN_SERVICE;
        try {
            notebooks.put(notebook);
        } catch (RuntimeException failure) {
            deleteInterface(notebook, region);
            throw failure;
        }
        return mapper.createObjectNode().put("NotebookInstanceArn", notebook.arn);
    }

    public synchronized ObjectNode describeNotebookInstance(JsonNode request, String region) {
        NotebookInstance notebook = notebook("DescribeNotebookInstance", request, region);
        ObjectNode out = mapper.createObjectNode();
        out.put("NotebookInstanceArn", notebook.arn);
        out.put("NotebookInstanceName", notebook.name);
        out.put("NotebookInstanceStatus", notebook.status);
        out.setAll(mapper.<ObjectNode>valueToTree(notebook.settings));
        if (notebook.networkInterfaceId != null) {
            out.put("NetworkInterfaceId", notebook.networkInterfaceId);
        }
        SageMakerNamedResources.putTimes(out, notebook);
        return out;
    }

    /** Changes a stopped instance's settings: those the request gives, and those it says to take away. */
    public synchronized ObjectNode updateNotebookInstance(JsonNode request, String region) {
        NotebookInstance notebook = notebook("UpdateNotebookInstance", request, region);
        requireStatus(notebook, "Updating", STOPPED);
        Map<String, Object> settings = new LinkedHashMap<>(notebook.settings);
        TAKEN_AWAY.forEach((member, setting) -> {
            if (JsonNodes.asBoolean(request.path(member), false)) {
                settings.remove(setting);
            }
        });
        Map<String, Object> given = SageMakerService.map(request);
        SETTINGS.forEach(setting -> take(settings, setting, given, setting));
        take(settings, LIFECYCLE_CONFIG, given, "LifecycleConfigName");
        if (((Number) settings.get(VOLUME_SIZE)).intValue() < ((Number) notebook.settings.get(VOLUME_SIZE)).intValue()) {
            throw SageMakerService.validation("The volume of Notebook Instance (" + notebook.arn + ") has "
                    + notebook.settings.get(VOLUME_SIZE) + " GB; its size can be increased, not decreased");
        }
        requireWhatItNames(settings, region);
        notebook.settings = settings;
        notebooks.changed(notebook);
        return mapper.createObjectNode();
    }

    /** Launches a stopped instance again, for a caller with the rights its creation needed outside SageMaker. */
    public synchronized ObjectNode startNotebookInstance(JsonNode request, String region, Caller caller) {
        NotebookInstance notebook = notebook("StartNotebookInstance", request, region);
        requireStatus(notebook, "Pending", STOPPED);
        requireMayLaunch(caller, notebook, region, true);
        notebook.status = IN_SERVICE;
        notebooks.changed(notebook);
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode stopNotebookInstance(JsonNode request, String region) {
        NotebookInstance notebook = notebook("StopNotebookInstance", request, region);
        requireStatus(notebook, "Stopping", IN_SERVICE);
        notebook.status = STOPPED;
        notebooks.changed(notebook);
        return mapper.createObjectNode();
    }

    /** Deletes a stopped instance with its network interface. */
    public synchronized ObjectNode deleteNotebookInstance(JsonNode request, String region, Caller caller) {
        NotebookInstance notebook = notebook("DeleteNotebookInstance", request, region);
        requireStatus(notebook, "Deleting", STOPPED);
        access.requireMayDelete(caller, region, notebook.networkInterfaceId, text(notebook.settings, "KmsKeyId"));
        deleteInterface(notebook, region);
        notebooks.delete(notebook);
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode listNotebookInstances(JsonNode request, String region) {
        SageMakerRequestShapes.check("ListNotebookInstances", request);
        String status = SageMakerService.text(request, "StatusEquals");
        String config = SageMakerService.text(request, "NotebookInstanceLifecycleConfigNameContains");
        String repository = SageMakerService.text(request, "DefaultCodeRepositoryContains");
        String additional = SageMakerService.text(request, "AdditionalCodeRepositoryEquals");
        return notebooks.list(request, region, "NotebookInstances", "Name",
                Map.of("Name", notebook -> notebook.name, "Status", notebook -> notebook.status, CREATION_TIME,
                        notebook -> SageMakerNamedResources.sortable(notebook.creationTime)),
                notebook -> (status == null || status.equals(notebook.status))
                        && contains(notebook, LIFECYCLE_CONFIG, config)
                        && contains(notebook, "DefaultCodeRepository", repository)
                        && (additional == null || additionalRepositories(notebook.settings).contains(additional)),
                notebook -> {
                    ObjectNode out = mapper.createObjectNode();
                    out.put("NotebookInstanceName", notebook.name);
                    out.put("NotebookInstanceArn", notebook.arn);
                    out.put("NotebookInstanceStatus", notebook.status);
                    for (String setting : List.of("InstanceType", LIFECYCLE_CONFIG, "DefaultCodeRepository",
                            "AdditionalCodeRepositories")) {
                        if (notebook.settings.containsKey(setting)) {
                            out.set(setting, mapper.valueToTree(notebook.settings.get(setting)));
                        }
                    }
                    SageMakerNamedResources.putTimes(out, notebook);
                    return out;
                });
    }

    public synchronized ObjectNode createLifecycleConfig(JsonNode request, String region) {
        SageMakerRequestShapes.check("CreateNotebookInstanceLifecycleConfig", request);
        NotebookLifecycleConfig config = lifecycleConfigs.named(new NotebookLifecycleConfig(), request,
                LIFECYCLE_CONFIG, region);
        if (lifecycleConfigs.find(region, config.name).isPresent()) {
            throw SageMakerService.validation("Unable to create Notebook Instance Lifecycle Config " + config.arn
                    + ". (Details: Notebook Instance Lifecycle Config already exists.)");
        }
        config.onCreate = scripts(request, "OnCreate");
        config.onStart = scripts(request, "OnStart");
        lifecycleConfigs.put(config);
        return mapper.createObjectNode().put("NotebookInstanceLifecycleConfigArn", config.arn);
    }

    public synchronized ObjectNode describeLifecycleConfig(JsonNode request, String region) {
        NotebookLifecycleConfig config = lifecycleConfig("DescribeNotebookInstanceLifecycleConfig", "describe",
                request, region);
        ObjectNode out = mapper.createObjectNode();
        out.put("NotebookInstanceLifecycleConfigArn", config.arn);
        out.put(LIFECYCLE_CONFIG, config.name);
        if (config.onCreate != null) {
            out.set("OnCreate", mapper.valueToTree(config.onCreate));
        }
        if (config.onStart != null) {
            out.set("OnStart", mapper.valueToTree(config.onStart));
        }
        SageMakerNamedResources.putTimes(out, config);
        return out;
    }

    /** Puts the scripts the request gives in place of the configuration's, and leaves the other. */
    public synchronized ObjectNode updateLifecycleConfig(JsonNode request, String region) {
        NotebookLifecycleConfig config = lifecycleConfig("UpdateNotebookInstanceLifecycleConfig", "update", request,
                region);
        if (request.hasNonNull("OnCreate")) {
            config.onCreate = scripts(request, "OnCreate");
        }
        if (request.hasNonNull("OnStart")) {
            config.onStart = scripts(request, "OnStart");
        }
        lifecycleConfigs.changed(config);
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode deleteLifecycleConfig(JsonNode request, String region) {
        NotebookLifecycleConfig config = lifecycleConfig("DeleteNotebookInstanceLifecycleConfig", "delete", request,
                region);
        lifecycleConfigs.delete(config);
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode listLifecycleConfigs(JsonNode request, String region) {
        SageMakerRequestShapes.check("ListNotebookInstanceLifecycleConfigs", request);
        return lifecycleConfigs.list(request, region, "NotebookInstanceLifecycleConfigs",
                CREATION_TIME, sortedByNameOrTime(), config -> true, config -> {
                    ObjectNode out = mapper.createObjectNode();
                    out.put(LIFECYCLE_CONFIG, config.name);
                    out.put("NotebookInstanceLifecycleConfigArn", config.arn);
                    SageMakerNamedResources.putTimes(out, config);
                    return out;
                });
    }

    public synchronized ObjectNode createCodeRepository(JsonNode request, String region) {
        SageMakerRequestShapes.check("CreateCodeRepository", request);
        CodeRepository repository = repositories.named(new CodeRepository(), request, "CodeRepositoryName", region);
        if (repositories.find(region, repository.name).isPresent()) {
            throw SageMakerService.validation("Cannot create already existing CodeRepository \"" + repository.arn
                    + "\"");
        }
        repository.gitConfig = SageMakerService.map(request.path("GitConfig"));
        repositories.put(repository);
        return mapper.createObjectNode().put("CodeRepositoryArn", repository.arn);
    }

    public synchronized ObjectNode describeCodeRepository(JsonNode request, String region) {
        return described(repository("DescribeCodeRepository", request, region));
    }

    /** Gives the repository the secret the request names; one naming none leaves it as it is. */
    public synchronized ObjectNode updateCodeRepository(JsonNode request, String region) {
        CodeRepository repository = repository("UpdateCodeRepository", request, region);
        String secret = SageMakerService.text(request.path("GitConfig"), "SecretArn");
        if (secret != null) {
            repository.gitConfig.put("SecretArn", secret);
        }
        repositories.changed(repository);
        return mapper.createObjectNode().put("CodeRepositoryArn", repository.arn);
    }

    public synchronized ObjectNode deleteCodeRepository(JsonNode request, String region) {
        CodeRepository repository = repository("DeleteCodeRepository", request, region);
        repositories.delete(repository);
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode listCodeRepositories(JsonNode request, String region) {
        SageMakerRequestShapes.check("ListCodeRepositories", request);
        return repositories.list(request, region, "CodeRepositorySummaryList", "Name",
                sortedByNameOrTime(), repository -> true, this::described);
    }

    private NotebookInstance notebook(String operation, JsonNode request, String region) {
        SageMakerRequestShapes.check(operation, request);
        return notebooks.find(region, SageMakerService.required(request, "NotebookInstanceName"))
                .orElseThrow(() -> SageMakerService.validation("RecordNotFound"));
    }

    private NotebookLifecycleConfig lifecycleConfig(String operation, String verb, JsonNode request, String region) {
        SageMakerRequestShapes.check(operation, request);
        String name = SageMakerService.required(request, LIFECYCLE_CONFIG);
        return lifecycleConfigs.find(region, name)
                .orElseThrow(() -> noLifecycleConfig(verb, name));
    }

    private static AwsException noLifecycleConfig(String verb, String name) {
        return SageMakerService.validation("Unable to " + verb + " Notebook Instance Lifecycle Config '" + name
                + "'. (Details: RecordNotFound)");
    }

    private CodeRepository repository(String operation, JsonNode request, String region) {
        SageMakerRequestShapes.check(operation, request);
        String name = SageMakerService.required(request, "CodeRepositoryName");
        return repositories.find(region, name).orElseThrow(() -> noRepository(region, name));
    }

    private AwsException noRepository(String region, String name) {
        return SageMakerService.validation("Cannot find CodeRepository: \"" + repositories.arn(region, name)
                + "\"");
    }

    private static void requireStatus(NotebookInstance notebook, String next, String status) {
        if (!status.equals(notebook.status)) {
            throw SageMakerService.validation("Status (" + notebook.status + ") not in ([" + status
                    + "]). Unable to transition to (" + next + ") for Notebook Instance (" + notebook.arn + ")");
        }
    }

    /** Refuses settings naming a lifecycle configuration or, by its name, a repository that isn't there. */
    private void requireWhatItNames(Map<String, Object> settings, String region) {
        String config = text(settings, LIFECYCLE_CONFIG);
        if (config != null && lifecycleConfigs.find(region, config).isEmpty()) {
            throw noLifecycleConfig("describe", config);
        }
        repositoriesByName(settings).forEach(name -> {
            if (repositories.find(region, name).isEmpty()) {
                throw noRepository(region, name);
            }
        });
    }

    private void requireMayLaunch(Caller caller, NotebookInstance notebook, String region, boolean again) {
        Collection<String> secrets = repositoriesByName(notebook.settings)
                .map(name -> repositories.find(region, name)
                        .map(repository -> text(repository.gitConfig, "SecretArn")).orElse(null))
                .filter(Objects::nonNull).distinct().toList();
        access.requireMayLaunch(caller, region, text(notebook.settings, "SubnetId"),
                strings(notebook.settings.get("SecurityGroups")), text(notebook.settings, "KmsKeyId"), secrets, again);
    }

    /** The interface of an instance in the caller's subnet, held so that no one deletes it from under it. */
    private String createInterface(NotebookInstance notebook, String subnetId, String region) {
        try {
            NetworkInterface made = ec2.createServiceNetworkInterface(region, subnetId,
                    "SageMaker Notebook Instance " + notebook.arn,
                    strings(notebook.settings.get("SecurityGroups")), "sagemaker-" + UUID.randomUUID());
            ec2.holdNetworkInterfaceForService(region, made.getNetworkInterfaceId());
            return made.getNetworkInterfaceId();
        } catch (AwsException refused) {
            throw SageMakerService.validation(refused.getMessage());
        }
    }

    private void deleteInterface(NotebookInstance notebook, String region) {
        if (notebook.networkInterfaceId == null) {
            return;
        }
        try {
            ec2.releaseNetworkInterfaceFromService(region, notebook.networkInterfaceId);
            ec2.deleteNetworkInterface(region, notebook.networkInterfaceId);
        } catch (AwsException e) {
            if (!"InvalidNetworkInterfaceID.NotFound".equals(e.getErrorCode())) {
                throw e;
            }
        }
    }

    private ObjectNode described(CodeRepository repository) {
        ObjectNode out = mapper.createObjectNode();
        out.put("CodeRepositoryName", repository.name);
        out.put("CodeRepositoryArn", repository.arn);
        out.set("GitConfig", mapper.valueToTree(repository.gitConfig));
        SageMakerNamedResources.putTimes(out, repository);
        return out;
    }

    private static <T extends NamedResource> Map<String, Function<T, String>> sortedByNameOrTime() {
        return Map.of("Name", resource -> resource.name,
                CREATION_TIME, resource -> SageMakerNamedResources.sortable(resource.creationTime),
                "LastModifiedTime", resource -> SageMakerNamedResources.sortable(resource.lastModifiedTime));
    }

    private static List<Map<String, Object>> scripts(JsonNode request, String member) {
        return request.hasNonNull(member) ? SageMakerService.listMap(request.path(member)) : null;
    }

    private static void take(Map<String, Object> settings, String setting, Map<String, Object> given, String member) {
        if (given.get(member) != null) {
            settings.put(setting, given.get(member));
        }
    }

    private static boolean contains(NotebookInstance notebook, String setting, String part) {
        String value = text(notebook.settings, setting);
        return part == null || value != null && value.contains(part);
    }

    /** The repositories of the settings that are named as SageMaker keeps them, and not by their URL. */
    private static Stream<String> repositoriesByName(Map<String, Object> settings) {
        List<String> named = new ArrayList<>(additionalRepositories(settings));
        named.add(text(settings, "DefaultCodeRepository"));
        return named.stream().filter(repository -> repository != null && !repository.startsWith("https://"));
    }

    private static List<String> additionalRepositories(Map<String, Object> settings) {
        return strings(settings.get("AdditionalCodeRepositories"));
    }

    private static List<String> strings(Object values) {
        return values instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    private static String text(Map<String, Object> settings, String setting) {
        return settings.get(setting) instanceof String value && !value.isEmpty() ? value : null;
    }
}
