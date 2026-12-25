package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.core.common.XmlTags;
import io.floci.aws.services.cloudfront.CloudFrontController.Page;
import io.floci.aws.services.cloudfront.model.VpcOrigin;
import io.floci.aws.services.cloudfront.model.VpcOriginEndpointConfig;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** The VPC origin operations of the CloudFront API. */
@Path("/2020-05-31")
public class CloudFrontVpcOriginController {

    private static final String XML = "application/xml";

    private final CloudFrontService cloudFront;
    private final CloudFrontVpcOriginService vpcOrigins;

    @Inject
    public CloudFrontVpcOriginController(CloudFrontService cloudFront, CloudFrontVpcOriginService vpcOrigins) {
        this.cloudFront = cloudFront;
        this.vpcOrigins = vpcOrigins;
    }

    @POST
    @Path("/vpc-origin")
    public Response createVpcOrigin(String body) {
        return answered(() -> {
            XmlElement request = XmlParser.extractElementTree(body, "CreateVpcOriginRequest");
            VpcOrigin origin = vpcOrigins.create(endpoint(child(request, "VpcOriginEndpointConfig")),
                    XmlTags.parse(body, "Tag", "Key", "Value"));
            return Response.fromResponse(accepted(origin))
                    .header("Location", "/2020-05-31/vpc-origin/" + origin.id()).build();
        });
    }

    @GET
    @Path("/vpc-origin/{Id}")
    public Response getVpcOrigin(@PathParam("Id") String id) {
        return answered(() -> {
            VpcOrigin origin = cloudFront.getVpcOrigin(id);
            return Response.ok(xml(origin), XML).header("ETag", origin.etag()).build();
        });
    }

    @PUT
    @Path("/vpc-origin/{Id}")
    public Response updateVpcOrigin(@PathParam("Id") String id, @HeaderParam("If-Match") String ifMatch, String body) {
        return answered(() -> accepted(vpcOrigins.update(id, ifMatch,
                endpoint(XmlParser.extractElementTree(body, "VpcOriginEndpointConfig")))));
    }

    @DELETE
    @Path("/vpc-origin/{Id}")
    public Response deleteVpcOrigin(@PathParam("Id") String id, @HeaderParam("If-Match") String ifMatch) {
        return answered(() -> accepted(vpcOrigins.delete(id, ifMatch)));
    }

    @GET
    @Path("/vpc-origin")
    public Response listVpcOrigins(@QueryParam("Marker") String marker,
                                   @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        return answered(() -> list("VpcOriginList", marker, maxItems,
                CloudFrontController.page(cloudFront.listVpcOrigins(marker,
                        CloudFrontController.paginationFetchLimit(maxItems)), maxItems, VpcOrigin::id),
                CloudFrontVpcOriginController::summary));
    }

    @GET
    @Path("/distributionsByVpcOriginId/{VpcOriginId}")
    public Response listDistributionsByVpcOriginId(@PathParam("VpcOriginId") String id,
                                                   @QueryParam("Marker") String marker,
                                                   @QueryParam("MaxItems") @DefaultValue("100") int maxItems) {
        return answered(() -> list("DistributionIdList", marker, maxItems,
                CloudFrontController.page(cloudFront.listDistributionsByVpcOriginId(id, marker,
                        CloudFrontController.paginationFetchLimit(maxItems)), maxItems, Function.identity()),
                distribution -> new XmlBuilder().elem("DistributionId", distribution).build()));
    }

    private static Response answered(Supplier<Response> operation) {
        try {
            return operation.get();
        } catch (AwsException failure) {
            return CloudFrontController.xmlErrorResponse(failure);
        }
    }

    private static Response accepted(VpcOrigin origin) {
        return Response.accepted(xml(origin)).type(XML).header("ETag", origin.etag()).build();
    }

    private static <T> Response list(String root, String marker, int maxItems, Page<T> page,
                                     Function<T, String> item) {
        XmlBuilder xml = new XmlBuilder().start(root, AwsNamespaces.CLOUDFRONT)
                .elem("Marker", marker == null ? "" : marker)
                .elem("NextMarker", page.nextMarker())
                .elem("MaxItems", maxItems)
                .elem("IsTruncated", page.truncated())
                .elem("Quantity", page.items().size());
        if (!page.items().isEmpty()) {
            xml.start("Items");
            page.items().forEach(each -> xml.raw(item.apply(each)));
            xml.end("Items");
        }
        return Response.ok(xml.end(root).build(), XML).build();
    }

    private static String xml(VpcOrigin origin) {
        VpcOriginEndpointConfig endpoint = origin.endpointConfig();
        XmlBuilder xml = new XmlBuilder().start("VpcOrigin", AwsNamespaces.CLOUDFRONT)
                .elem("Id", origin.id())
                .elem("Arn", origin.arn())
                .elem("AccountId", origin.accountId())
                .elem("Status", origin.status())
                .elem("CreatedTime", origin.createdTime().toString())
                .elem("LastModifiedTime", origin.lastModifiedTime().toString())
                .start("VpcOriginEndpointConfig")
                .elem("Name", endpoint.name())
                .elem("Arn", endpoint.arn())
                .elem("HTTPPort", endpoint.httpPort())
                .elem("HTTPSPort", endpoint.httpsPort())
                .elem("OriginProtocolPolicy", endpoint.originProtocolPolicy());
        if (endpoint.originSslProtocols() != null) {
            xml.start("OriginSslProtocols").elem("Quantity", endpoint.originSslProtocols().size()).start("Items");
            endpoint.originSslProtocols().forEach(protocol -> xml.elem("SslProtocol", protocol));
            xml.end("Items").end("OriginSslProtocols");
        }
        return xml.elem("IpAddressType", endpoint.ipAddressType())
                .end("VpcOriginEndpointConfig").end("VpcOrigin").build();
    }

    private static String summary(VpcOrigin origin) {
        return new XmlBuilder().start("VpcOriginSummary")
                .elem("Id", origin.id())
                .elem("Name", origin.endpointConfig().name())
                .elem("Status", origin.status())
                .elem("CreatedTime", origin.createdTime().toString())
                .elem("LastModifiedTime", origin.lastModifiedTime().toString())
                .elem("Arn", origin.arn())
                .elem("AccountId", origin.accountId())
                .elem("OriginEndpointArn", origin.endpointConfig().arn())
                .elem("IpAddressType", origin.endpointConfig().ipAddressType())
                .end("VpcOriginSummary").build();
    }

    private static VpcOriginEndpointConfig endpoint(XmlElement element) {
        if (element == null) {
            return null;
        }
        return new VpcOriginEndpointConfig(text(element, "Name"), text(element, "Arn"), port(element, "HTTPPort"),
                port(element, "HTTPSPort"), text(element, "OriginProtocolPolicy"),
                sslProtocols(child(element, "OriginSslProtocols")), text(element, "IpAddressType"));
    }

    private static List<String> sslProtocols(XmlElement element) {
        if (element == null) {
            return null;
        }
        XmlElement items = child(element, "Items");
        List<String> protocols = items == null ? List.of() : items.children().stream()
                .filter(item -> "SslProtocol".equals(item.name())).map(XmlElement::text).toList();
        if (!String.valueOf(protocols.size()).equals(text(element, "Quantity"))) {
            throw new AwsException("InconsistentQuantities",
                    "The value of Quantity and the size of Items don't match.", 400);
        }
        return protocols;
    }

    private static XmlElement child(XmlElement element, String name) {
        return element == null ? null : element.child(name);
    }

    private static String text(XmlElement element, String name) {
        XmlElement child = element.child(name);
        return child == null || child.text().isEmpty() ? null : child.text();
    }

    private static Integer port(XmlElement element, String name) {
        String text = text(element, name);
        try {
            return text == null ? null : Integer.valueOf(text);
        } catch (NumberFormatException notANumber) {
            throw new AwsException("InvalidArgument", "The parameter " + name + " must be a number.", 400);
        }
    }
}
