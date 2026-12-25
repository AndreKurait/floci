package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.InstanceIdentitySignature;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.util.List;
import java.util.Optional;

/**
 * Whether a RegisterContainerInstance call may name the EC2 instance of the identity document it sends. The tasks placed
 * on the container instance get the metadata of that EC2 instance with the credentials in it, have its role pull their
 * images and run in its VPC. So the document has to come from the metadata service of an instance the caller's account
 * has in the Region of the call, which its signature shows.
 */
@ApplicationScoped
public class RegisteredInstanceIdentity {

    private final InstanceIdentitySignature signatures;
    private final Ec2Service ec2;
    private final IamService iam;
    private final RegionResolver regionResolver;

    @Inject
    public RegisteredInstanceIdentity(InstanceIdentitySignature signatures, Ec2Service ec2,
                                      IamService iam, RegionResolver regionResolver) {
        this.signatures = signatures;
        this.ec2 = ec2;
        this.iam = iam;
        this.regionResolver = regionResolver;
    }

    /** One that accepts no document, as nothing signs with its key, and no instance profile. */
    static RegisteredInstanceIdentity acceptingNone() {
        return new RegisteredInstanceIdentity(new InstanceIdentitySignature(), null, null, null);
    }

    /**
     * Refuses the call unless it sends neither a document nor a signature, and so names no EC2 instance, or both fit.
     * AWS's evaluation suite records the first two messages, for text that is no document and for an empty one, and the
     * third for a call that sends neither.
     */
    void check(String document, String signature, String region) {
        if (isBlank(document) && isBlank(signature)) {
            return;
        }
        JsonNode fields = isBlank(document) ? MissingNode.getInstance() : fields(document);
        if (fields.isObject() && isBlank(JsonNodes.asText(fields.path("accountId"), null))) {
            throw invalid("accountId cannot be blank.");
        }
        if (!signatures.matches(document, signature)) {
            throw invalid("The identity document and identity document signature were not valid.");
        }
        String account = regionResolver.getAccountId();
        Optional<Instance> instance = account.equals(JsonNodes.asText(fields.path("accountId"), null))
                && region.equals(JsonNodes.asText(fields.path("region"), null))
                ? ec2.findInstanceForAccount(account, region, JsonNodes.asText(fields.path("instanceId"), ""))
                : Optional.empty();
        if (instance.filter(RegisteredInstanceIdentity::exists).isEmpty()) {
            throw new AwsException("ClientException", "instanceIdentityDocument names no EC2 instance of account "
                    + account + " in " + region + ".", 400);
        }
    }

    /**
     * Refuses an instance profile IAM does not hold: the caller could pass no role with it, and the tasks would get the
     * credentials of the one somebody creates under that name later.
     */
    void checkProfile(List<Attribute> attributes) {
        for (Attribute attribute : attributes) {
            if (EcsService.IAM_INSTANCE_PROFILE_ATTRIBUTE.equals(attribute.name()) && (iam == null
                    || IamService.instanceProfileNamed(iam, regionResolver.getAccountId(), attribute.value()).isEmpty())) {
                throw new AwsException("InvalidParameterException", "Attribute "
                        + EcsService.IAM_INSTANCE_PROFILE_ATTRIBUTE + " must be the ARN of an instance profile of the"
                        + " calling account: " + attribute.value(), 400);
            }
        }
    }

    private static JsonNode fields(String document) {
        try {
            JsonNode fields = JacksonConfig.jsonMapper().readTree(document);
            if (fields.isObject()) {
                return fields;
            }
        } catch (JacksonException _) {
            // Refused below, as any other text that is no document.
        }
        throw invalid("An identity document was provided, but not valid.");
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    private static boolean exists(Instance instance) {
        return instance.getState() != null && !"shutting-down".equals(instance.getState().getName())
                && !"terminated".equals(instance.getState().getName());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
