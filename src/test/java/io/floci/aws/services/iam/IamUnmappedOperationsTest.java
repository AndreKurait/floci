package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An operation is checked as the IAM action of its own name unless a generated table says otherwise. Where AWS has no
 * such action, no least-privilege policy allows the operation and a policy naming it grants what AWS would not:
 * StartBulkPutItems was checked as {@code dynamodb:StartBulkPutItems}, which is no action. {@code
 * iam-authorized-actions.json} lists the operations whose name is no action, that the Service Reference authorizes as
 * others and that it maps to none ({@code unmappedOperations}). Each of a service in the resource table is checked as its
 * parts' actions there, or is listed here once somebody has looked at it.
 */
class IamUnmappedOperationsTest {

    /** Operations Floci does not serve: map one here to the actions AWS's pages say it needs when one is added. */
    private static final List<String> NOT_SERVED = List.of(
            "cassandra:DeleteKeyspace", "cassandra:DeleteTable", "cassandra:DeleteType",
            "cassandra:GetTableAutoScalingSettings", "cassandra:UpdateKeyspace", "cassandra:UpdateTable",
            "cloudtrail:ListInsightsMetricData",
            "dms:ModifyDataProvider", "dms:ModifyInstanceProfile", "dms:ModifyMigrationProject",
            "ecr:ListImageReferrers",
            "lightsail:UpdateSubdomainAssociation",
            "route53:ListResourceRecordSetChanges",
            "sagemaker:MoveClusterNodes",
            "support:CompleteAttachmentUpload", "support:DescribeAttachmentUploadStatus",
            "support:GetAttachmentDownloadLink", "support:GetAttachmentUploadLinks",
            "timestream:Query");

    /** Creates a role from a template, and no account holds one, so every request is answered {@code NoSuchEntity}. */
    private static final String ANSWERED_WITHOUT_EFFECT = "iam:AcquireRole";

    @Test
    void everyOperationWhoseNameIsNoActionOfItsServiceIsMappedOrReviewed() throws IOException {
        JsonNode resources = read("iam-request-resources.json");
        Set<String> unmapped = new TreeSet<>();
        read("iam-authorized-actions.json").path("unmappedOperations").properties().forEach(namespace -> {
            if (!resources.path("namespaces").has(namespace.getKey())
                    && !resources.path("notCovered").has(namespace.getKey())) {
                return;
            }
            namespace.getValue().properties().forEach(operation -> {
                String name = namespace.getKey() + ":" + operation.getKey();
                if (!resources.path("operations").path(name).has("actions")) {
                    unmapped.add(name);
                }
            });
        });

        Set<String> reviewed = new TreeSet<>(NOT_SERVED);
        reviewed.add(ANSWERED_WITHOUT_EFFECT);
        assertEquals(reviewed, unmapped, "AWS checks an operation as actions Floci does not: map it in "
                + "regen_iam_authorized_actions.py, or list it here with the reason");
    }

    private static JsonNode read(String table) throws IOException {
        try (InputStream in = IamAuthorizedActions.class.getResourceAsStream("/aws/" + table)) {
            return JacksonConfig.jsonMapper().readTree(in);
        }
    }
}
