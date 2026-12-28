package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.apigateway.ApiGatewayClientCertificateService;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the client certificates API Gateway generates; the description and the tags update in place. */
@ApplicationScoped
public class ApiGatewayClientCertificateCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::ApiGateway::ClientCertificate";

    private final ApiGatewayService apiGateway;
    private final ApiGatewayClientCertificateService certificates;

    @Inject
    public ApiGatewayClientCertificateCfnProvisioner(ApiGatewayService apiGateway,
                                                     ApiGatewayClientCertificateService certificates) {
        this.apiGateway = apiGateway;
        this.certificates = certificates;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub;
        CfnExceptions.refuseReadOnly(props, List.of("ClientCertificateId"));
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String region = ctx.region();
        String description = text(values(r, props, ctx), "Description");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            ctx.requireCreate(r, props);
            r.setPhysicalId(certificates.generate(region, description, tags).id());
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> certificates.setDescription(region, r.getPhysicalId(), description));
        }
        r.getAttributes().put("ClientCertificateId", r.getPhysicalId());
        settle(r, tags, digest);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> apiGateway.deleteClientCertificate(region, physicalId),
                "NotFoundException");
    }

    /** What an update changes, and so not the private key, which stays with the service. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        return Collections.singletonMap("description", certificates.get(region, physicalId).description());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        certificates.setDescription(region, physicalId, text(held, "description"));
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return certificates.get(region, id).tags();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        certificates.tag(region, id, tags);
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        certificates.untag(region, id, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
