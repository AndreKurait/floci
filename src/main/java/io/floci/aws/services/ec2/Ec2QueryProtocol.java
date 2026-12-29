package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The EC2 Query protocol's parameter and response shapes, shared by the handlers that serve EC2
 * actions: numbered members ({@code Name.1}, {@code Name.2}), {@code Filter.N} entries, optional
 * booleans and integers, the {@code tagSet} element and the response envelope.
 */
final class Ec2QueryProtocol {

    private static final int MAX_FILTER_VALUES = 200;

    private Ec2QueryProtocol() {
    }

    /** The values of {@code prefix.1}, {@code prefix.2}, ... up to the first one missing. */
    static List<String> getList(MultivaluedMap<String, String> p, String prefix) {
        List<String> result = new ArrayList<>();
        for (int i = 1; ; i++) {
            String v = p.getFirst(prefix + "." + i);
            if (v == null) {
                break;
            }
            result.add(v);
        }
        return result;
    }

    /** The numbered values of each prefix in turn. */
    static List<String> getList(MultivaluedMap<String, String> p, String... prefixes) {
        List<String> result = new ArrayList<>();
        for (String prefix : prefixes) {
            result.addAll(getList(p, prefix));
        }
        return result;
    }

    /**
     * Returns filters as a list of entries to preserve multiple filters with the same name
     * (AND semantics across filters, OR within values of the same filter). One without a name is refused: left out,
     * the answer would hold what the caller meant to exclude.
     */
    static List<Map.Entry<String, List<String>>> getFiltersList(MultivaluedMap<String, String> p) {
        List<Map.Entry<String, List<String>>> filters = new ArrayList<>();
        int values = 0;
        for (AwsQueryLists.IndexedMember filter : AwsQueryLists.members(p, "Filter", null)) {
            String name = p.getFirst(filter.prefix() + ".Name");
            if (name == null) {
                throw new AwsException("InvalidParameterValue", "The filter 'null' is invalid", 400);
            }
            List<String> wanted = getList(p, filter.prefix() + ".Value");
            values += wanted.size();
            filters.add(new AbstractMap.SimpleEntry<>(name, wanted));
        }
        if (values > MAX_FILTER_VALUES) {
            throw new AwsException("FilterLimitExceeded", "The maximum number of filter values specified on a single "
                    + "call is " + MAX_FILTER_VALUES, 400);
        }
        return filters;
    }

    /** The boolean member, or null when it is absent or blank. */
    static Boolean boolParam(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        return isSet(value) ? Boolean.valueOf(Boolean.parseBoolean(value)) : null;
    }

    /** The integer member, or null when it is absent or blank; anything else is refused. */
    static Integer intParam(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (!isSet(value)) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", name + " is not a valid integer.", 400);
        }
    }

    /** The {@code field} of each entry of {@code list} that has one. */
    static List<String> fieldOfEach(MultivaluedMap<String, String> p, String list, String field) {
        return AwsQueryLists.members(p, list, null).stream().map(entry -> p.getFirst(entry.prefix() + "." + field))
                .filter(Ec2QueryProtocol::isSet).toList();
    }

    /** Whether any member's name starts with {@code prefix}. */
    static boolean anyParamStartsWith(MultivaluedMap<String, String> p, String prefix) {
        for (String name : p.keySet()) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** A resource's tags as the {@code tagSet} element, {@code <tagSet/>} when it has none. */
    static String tagSetXml(List<Tag> tagList) {
        if (tagList == null || tagList.isEmpty()) {
            return "<tagSet/>";
        }
        XmlBuilder xml = new XmlBuilder().start("tagSet");
        for (Tag tag : tagList) {
            xml.start("item")
                    .elem("key", tag.getKey())
                    .elem("value", tag.getValue())
                    .end("item");
        }
        xml.end("tagSet");
        return xml.build();
    }

    /** {@code <ActionResponse>} opened in the EC2 namespace, with its request id. */
    static XmlBuilder startResponse(String action) {
        return new XmlBuilder().start(action + "Response", AwsNamespaces.EC2)
                .elem("requestId", UUID.randomUUID().toString());
    }

    /** Closes the response {@link #startResponse} opened and answers with it. */
    static Response endResponse(XmlBuilder xml, String action) {
        return xmlResponse(xml.end(action + "Response").build());
    }

    static Response xmlResponse(String xml) {
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    /** The response of an action that answers only {@code <return>true</return>}. */
    static Response booleanResponse(String action) {
        return endResponse(startResponse(action).elem("return", "true"), action);
    }

    static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }
}
