package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryLists.IndexedMember;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.elbv2.ElbV2TrustStoreFiles.Kind;
import io.floci.aws.services.elbv2.model.TrustStore;
import io.floci.aws.services.elbv2.model.TrustStoreRevocation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** The operations on trust stores. No trust store is shared between accounts. */
@ApplicationScoped
public class ElbV2TrustStoreHandler {

    private final ElbV2Service service;
    private final ElbV2TrustStores trustStores;
    private final ElbV2TrustStoreFiles files;

    @Inject
    public ElbV2TrustStoreHandler(ElbV2Service service, ElbV2TrustStores trustStores, ElbV2TrustStoreFiles files) {
        this.service = service;
        this.trustStores = trustStores;
        this.files = files;
    }

    Response create(MultivaluedMap<String, String> p, Map<String, String> tags, String region) {
        String name = p.getFirst("Name");
        trustStores.requireNewName(region, name);
        TrustStore created = service.createTrustStore(region, name, bundle(p), tags);
        return answer("CreateTrustStore", xml -> trustStores(xml, List.of(created)));
    }

    Response modify(MultivaluedMap<String, String> p, String region) {
        String arn = required(p, "TrustStoreArn");
        trustStores.require(region, arn);
        TrustStore changed = trustStores.replaceBundle(region, arn, bundle(p));
        return answer("ModifyTrustStore", xml -> trustStores(xml, List.of(changed)));
    }

    Response delete(MultivaluedMap<String, String> p, String region) {
        service.deleteTrustStore(region, required(p, "TrustStoreArn"));
        return answer("DeleteTrustStore", xml -> { });
    }

    Response describe(MultivaluedMap<String, String> p, String region) {
        PaginatedResult<TrustStore> page = ElbV2QueryHandler.page(p, trustStores.describe(region,
                AwsQueryLists.values(p, "TrustStoreArns", null), AwsQueryLists.values(p, "Names", null)),
                TrustStore::trustStoreArn);
        return answer("DescribeTrustStores", xml -> {
            trustStores(xml, page.items());
            xml.elem("NextMarker", page.nextToken());
        });
    }

    Response addRevocations(MultivaluedMap<String, String> p, String region) {
        String arn = required(p, "TrustStoreArn");
        trustStores.require(region, arn);
        List<String> lists = new ArrayList<>();
        for (IndexedMember member : AwsQueryLists.members(p, "RevocationContents", null)) {
            String content = member.prefix() + ".";
            String type = p.getFirst(content + "RevocationType");
            if (type != null && !ElbV2TrustStores.CRL.equals(type)) {
                throw new AwsException("ValidationError", "The value of revocationType must be CRL.", 400);
            }
            lists.add(files.read(Kind.REVOCATION_LIST, required(p, content + "S3Bucket"), required(p, content + "S3Key"),
                    optional(p, content + "S3ObjectVersion")));
        }
        List<TrustStoreRevocation> added = trustStores.addRevocations(region, arn, lists);
        return answer("AddTrustStoreRevocations", xml -> revocations(xml, arn, added));
    }

    Response removeRevocations(MultivaluedMap<String, String> p, String region) {
        List<Long> ids = revocationIds(p);
        if (ids.isEmpty()) {
            throw new AwsException("ValidationError", "RevocationIds is required.", 400);
        }
        trustStores.removeRevocations(region, required(p, "TrustStoreArn"), ids);
        return answer("RemoveTrustStoreRevocations", xml -> { });
    }

    Response describeRevocations(MultivaluedMap<String, String> p, String region) {
        TrustStore store = trustStores.require(region, required(p, "TrustStoreArn"));
        List<Long> ids = revocationIds(p);
        PaginatedResult<TrustStoreRevocation> page = ElbV2QueryHandler.page(p, ids.isEmpty() ? store.revocations()
                        : ids.stream().distinct().map(id -> ElbV2TrustStores.revocation(store, id)).toList(),
                revocation -> String.valueOf(revocation.revocationId()));
        return answer("DescribeTrustStoreRevocations", xml -> {
            revocations(xml, store.trustStoreArn(), page.items());
            xml.elem("NextMarker", page.nextToken());
        });
    }

    Response describeAssociations(MultivaluedMap<String, String> p, String region) {
        String arn = trustStores.require(region, required(p, "TrustStoreArn")).trustStoreArn();
        PaginatedResult<String> page = ElbV2QueryHandler.page(p, service.trustStoreListeners(region, arn),
                listener -> listener);
        return answer("DescribeTrustStoreAssociations", xml -> {
            xml.start("TrustStoreAssociations");
            page.items().forEach(listener ->
                    xml.start("member").elem("ResourceArn", listener).end("member"));
            xml.end("TrustStoreAssociations").elem("NextMarker", page.nextToken());
        });
    }

    /** Every listener with the trust store is of its own account, so there is no association to delete. */
    Response deleteSharedAssociation(MultivaluedMap<String, String> p, String region) {
        String arn = trustStores.require(region, required(p, "TrustStoreArn")).trustStoreArn();
        if (service.trustStoreListeners(region, arn).contains(required(p, "ResourceArn"))) {
            throw new AwsException("DeleteAssociationSameAccount",
                    "The specified association can't be within the same account.", 400);
        }
        throw new AwsException("AssociationNotFound", "The specified association does not exist.", 400);
    }

    Response bundleLink(MultivaluedMap<String, String> p, String region) {
        TrustStore store = trustStores.require(region, required(p, "TrustStoreArn"));
        String link = files.link(store.trustStoreArn(), "ca-certificates-bundle.pem", store.caCertificatesBundle());
        return answer("GetTrustStoreCaCertificatesBundle", xml -> xml.elem("Location", link));
    }

    Response revocationLink(MultivaluedMap<String, String> p, String region) {
        TrustStore store = trustStores.require(region, required(p, "TrustStoreArn"));
        TrustStoreRevocation revocation = ElbV2TrustStores.revocation(store, revocationId(required(p, "RevocationId")));
        String link = files.link(store.trustStoreArn(), "revocation-" + revocation.revocationId() + ".pem",
                revocation.content());
        return answer("GetTrustStoreRevocationContent", xml -> xml.elem("Location", link));
    }

    private String bundle(MultivaluedMap<String, String> p) {
        return files.read(Kind.BUNDLE, required(p, "CaCertificatesBundleS3Bucket"),
                required(p, "CaCertificatesBundleS3Key"), optional(p, "CaCertificatesBundleS3ObjectVersion"));
    }

    private static List<Long> revocationIds(MultivaluedMap<String, String> p) {
        return AwsQueryLists.values(p, "RevocationIds", null).stream().map(ElbV2TrustStoreHandler::revocationId)
                .toList();
    }

    private static long revocationId(String id) {
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "'" + id + "' is not a valid revocation ID.", 400);
        }
    }

    private static String required(MultivaluedMap<String, String> p, String name) {
        String value = optional(p, name);
        if (value == null) {
            throw new AwsException("ValidationError", name + " is required.", 400);
        }
        return value;
    }

    private static String optional(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        return value == null || value.isBlank() ? null : value;
    }

    private static void trustStores(XmlBuilder xml, List<TrustStore> stores) {
        xml.start("TrustStores");
        for (TrustStore store : stores) {
            xml.start("member").elem("Name", store.name()).elem("TrustStoreArn", store.trustStoreArn())
                    .elem("Status", TrustStore.ACTIVE)
                    .elem("NumberOfCaCertificates", String.valueOf(store.numberOfCaCertificates()))
                    .elem("TotalRevokedEntries", String.valueOf(store.totalRevokedEntries())).end("member");
        }
        xml.end("TrustStores");
    }

    private static void revocations(XmlBuilder xml, String trustStoreArn, List<TrustStoreRevocation> revocations) {
        xml.start("TrustStoreRevocations");
        for (TrustStoreRevocation revocation : revocations) {
            xml.start("member").elem("TrustStoreArn", trustStoreArn)
                    .elem("RevocationId", String.valueOf(revocation.revocationId()))
                    .elem("RevocationType", revocation.revocationType())
                    .elem("NumberOfRevokedEntries", String.valueOf(revocation.numberOfRevokedEntries())).end("member");
        }
        xml.end("TrustStoreRevocations");
    }

    private static Response answer(String operation, Consumer<XmlBuilder> result) {
        XmlBuilder xml = new XmlBuilder().start(operation + "Response", AwsNamespaces.ELB_V2).start(operation + "Result");
        result.accept(xml);
        xml.end(operation + "Result").raw(AwsQueryResponse.responseMetadata()).end(operation + "Response");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }
}
