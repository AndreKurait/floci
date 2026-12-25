package io.floci.aws.services.ses;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Html;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Serves the functional list-management unsubscribe link that {@code SendEmail} injects into a
 * single-recipient {@code ListManagementOptions} message (the {@code List-Unsubscribe} header and the
 * {@code {{amazonSESUnsubscribeUrl}}} body placeholder). AWS hosts this on an opaque endpoint; Floci
 * hosts its own so the link actually resolves and updates the contact's subscription.
 *
 * <p>{@code GET} handles a browser click and only renders a confirmation page — it does not change any
 * subscription, matching the AWS landing-page behavior and avoiding the RFC 8058 hazard where mail
 * clients or link-preview bots that prefetch the URL would otherwise silently opt the contact out.
 * The actual opt-out runs on {@code POST} (the RFC 8058 one-click request the confirmation form
 * submits), which opts the contact out of the given topic, or the whole list when no topic is given.
 *
 * <p>The link is followed without credentials, so it names the sending account in {@code accountId}. A link
 * without one, as earlier versions built, applies to the request's own account.
 *
 * <p>Unlike AWS's opaque hosted token, the link carries its target in readable query parameters, with a
 * {@code signature} over them made with a key Floci stores with the contact list. With IAM enforcement on, a link
 * without the signature that goes with its parameters is refused, so only somebody who holds a message's link can
 * opt its recipient out, as on AWS. With enforcement off the signature is not looked at, and any contact can be
 * opted out, as every other operation of Floci is open then.
 */
@Path("/_aws/ses/unsubscribe")
public class SesUnsubscribeController {

    private final SesContactService contactService;
    private final RequestContext requestContext;
    private final IamEnforcementFilter iamEnforcement;

    @Inject
    public SesUnsubscribeController(SesContactService contactService, RequestContext requestContext,
                                    IamEnforcementFilter iamEnforcement) {
        this.contactService = contactService;
        this.requestContext = requestContext;
        this.iamEnforcement = iamEnforcement;
    }

    @GET
    @Produces(MediaType.TEXT_HTML)
    public Response unsubscribeGet(@QueryParam("accountId") String accountId,
                                   @QueryParam("region") String region,
                                   @QueryParam("contactList") String contactList,
                                   @QueryParam("topic") String topic,
                                   @QueryParam("address") String address,
                                   @QueryParam("signature") String signature) {
        Response invalid = validate(accountId, region, contactList, topic, address, signature);
        if (invalid != null) {
            return invalid;
        }
        // A browser click only lands on a confirmation page; the opt-out is performed by the POST that
        // the form submits, so a client or bot prefetching the link cannot unsubscribe the contact.
        String html = "<!doctype html>\n"
                + "<html lang=\"en\"><head><meta charset=\"utf-8\"><title>Unsubscribe</title></head>\n"
                + "<body>\n"
                + "<p>Unsubscribe " + Html.escape(address) + " from " + Html.escape(scopeLabel(topic))
                + " on contact list &#39;" + Html.escape(contactList) + "&#39;?</p>\n"
                + "<form method=\"post\" action=\""
                + Html.escape("?" + linkQuery(accountId, region, contactList, topic, address, signature)) + "\">\n"
                // RFC 8058 one-click parameter, so the form's POST body matches the advertised
                // List-Unsubscribe-Post: List-Unsubscribe=One-Click header.
                + "<input type=\"hidden\" name=\"List-Unsubscribe\" value=\"One-Click\">\n"
                + "<button type=\"submit\">Unsubscribe</button>\n"
                + "</form>\n"
                + "</body></html>\n";
        return Response.ok(html).build();
    }

    @POST
    @Produces(MediaType.TEXT_PLAIN)
    public Response unsubscribePost(@QueryParam("accountId") String accountId,
                                    @QueryParam("region") String region,
                                    @QueryParam("contactList") String contactList,
                                    @QueryParam("topic") String topic,
                                    @QueryParam("address") String address,
                                    @QueryParam("signature") String signature) {
        Response invalid = validate(accountId, region, contactList, topic, address, signature);
        if (invalid != null) {
            return invalid;
        }
        try {
            requestContext.asAccount(accountOf(accountId), () -> {
                contactService.unsubscribeContact(contactList, address, topic, region);
                return null;
            });
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus()).entity(e.getMessage()).build();
        }
        return Response.ok(address + " has been unsubscribed from " + scopeLabel(topic)
                + " on contact list '" + contactList + "'.").build();
    }

    private Response validate(String accountId, String region, String contactList, String topic, String address,
                              String signature) {
        // The injected unsubscribe link always carries the region, so require it rather than
        // defaulting — defaulting could opt a contact out in the wrong region.
        if (region == null || region.isBlank() || contactList == null || contactList.isBlank()
                || address == null || address.isBlank()) {
            return Response.status(400).entity("region, contactList and address are required.").build();
        }
        // The configured default account need not be 12 digits, and its links name it as it is.
        if (accountId != null && !AccountResolver.isAccountId(accountId)
                && !accountId.equals(requestContext.getAccountId())) {
            return Response.status(400).entity("accountId must be a 12-digit AWS account ID.").build();
        }
        if (iamEnforcement.enforces() && !requestContext.asAccount(accountOf(accountId), () ->
                contactService.verifiesUnsubscribeLink(signature, contactList, topic, address, region))) {
            return Response.status(403).entity("The unsubscribe link is not valid.").build();
        }
        return null;
    }

    private String accountOf(String accountId) {
        return accountId == null ? requestContext.getAccountId() : accountId;
    }

    private static String scopeLabel(String topic) {
        return (topic == null || topic.isBlank()) ? "all topics" : "topic '" + topic + "'";
    }

    /** The query of an unsubscribe link, shared by the link in a message and the confirmation form. */
    static String linkQuery(String accountId, String region, String contactList, String topic, String address,
                            String signature) {
        StringBuilder sb = new StringBuilder("region=").append(enc(region))
                .append("&contactList=").append(enc(contactList))
                .append("&address=").append(enc(address));
        if (topic != null && !topic.isBlank()) {
            sb.append("&topic=").append(enc(topic));
        }
        if (accountId != null) {
            sb.append("&accountId=").append(enc(accountId));
        }
        if (signature != null) {
            sb.append("&signature=").append(enc(signature));
        }
        return sb.toString();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
