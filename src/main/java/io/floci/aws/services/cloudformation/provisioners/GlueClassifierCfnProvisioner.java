package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Classifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::Glue::Classifier}, whose {@code Ref} and {@code Name} attribute are the name.
 *
 * <p>The template gives one of the four kinds, which holds the name. {@code UpdateClassifier} keeps a setting of a
 * grok classifier that it is given no value for, so a rollback stores the classifier of before instead of making
 * another update.
 */
@ApplicationScoped
public class GlueClassifierCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::Glue::Classifier";
    private static final String SNAPSHOT = "__FlociGlueClassifierUpdateSnapshot";
    private static final int NAME_MAX = 255;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final GlueService glue;
    private final GlueJsonHandler handler;

    @Inject
    public GlueClassifierCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        this.glue = glue;
        this.handler = handler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        ObjectNode classifier = request(props, ctx);
        ObjectNode definition = classifier.valueStream().findFirst().map(JsonNode::asObject)
                .orElseGet(MAPPER::createObjectNode);
        // A stack from before the type had a provisioner holds a stub here, which names nothing.
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        NamedChange change = ctx.changes(TYPE, props, definition.path("Name").stringValue(null), r.getLogicalId(),
                NAME_MAX, false, UnaryOperator.identity(), stub);
        String name = change.name();
        definition.put("Name", name);
        if (ctx.isUpdate() && !stub && !change.replaces()) {
            ObjectNode snapshot = MAPPER.createObjectNode();
            snapshot.set("held", MAPPER.valueToTree(glue.getClassifier(name)));
            r.getAttributes().put(SNAPSHOT, snapshot.toString());
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r),
                    () -> call("UpdateClassifier", classifier, ctx.region()));
        } else {
            create(name, classifier, ctx.region());
        }
        r.setPhysicalId(name);
        r.getAttributes().put("Name", name);
    }

    /** The properties as Glue's create and update calls take them. */
    private static ObjectNode request(JsonNode props, ProvisionContext ctx) {
        ObjectNode request = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine()).deepCopy().asObject();
        CfnExceptions.refuseReadOnly(request, CfnUpdateRules.of(TYPE).readOnly());
        if (request.path("CsvClassifier") instanceof ObjectNode csv && csv.has("ContainsCustomDatatype")) {
            csv.set("CustomDatatypes", csv.remove("ContainsCustomDatatype"));
        }
        return request;
    }

    private void create(String name, ObjectNode classifier, String region) {
        try {
            call("CreateClassifier", classifier, region);
        } catch (AwsException e) {
            throw "AlreadyExistsException".equals(e.getErrorCode()) ? CfnExceptions.alreadyExists(TYPE, name) : e;
        }
    }

    private void call(String action, ObjectNode request, String region) {
        GlueSecurityCfnProvisioner.call(handler, action, request, region);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        glue.putClassifier(MAPPER.convertValue(snapshot.path("held"), Classifier.class));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> glue.deleteClassifier(physicalId),
                "EntityNotFoundException");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
