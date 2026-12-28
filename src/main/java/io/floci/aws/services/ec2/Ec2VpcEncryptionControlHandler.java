package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.ec2.Ec2VpcEncryptionControlService.Settings;
import io.floci.aws.services.ec2.model.AccountVpcEncryptionControl;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.VpcEncryptionControl;
import io.floci.aws.services.ec2.model.VpcEncryptionExclusion;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.floci.aws.services.ec2.Ec2QueryProtocol.anyParamStartsWith;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.endResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getFiltersList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.getList;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.isSet;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.startResponse;
import static io.floci.aws.services.ec2.Ec2QueryProtocol.tagSetXml;

/** The wire shapes of the VPC encryption control operations, reached through {@link Ec2QueryHandler}. */
class Ec2VpcEncryptionControlHandler {

    private static final Set<String> FILTERS = Set.of("mode", "state", "tag-key", "vpc-encryption-control-id",
            "vpc-id");
    private static final String VPC_MEMBER = "VpcEncryptionControl.";
    private static final String TOKENS = "ec2-vpc-encryption";
    private static final int MIN_PAGE = 5;
    private static final int MAX_PAGE = 1000;

    private final Ec2VpcEncryptionControlService controls;
    private final Ec2Service ec2;
    private final Function<Instant, String> time;

    Ec2VpcEncryptionControlHandler(Ec2VpcEncryptionControlService controls, Ec2Service ec2,
                                   Function<Instant, String> time) {
        this.controls = controls;
        this.ec2 = ec2;
        this.time = time;
    }

    Response create(MultivaluedMap<String, String> p, String region, List<Tag> tags) {
        Ec2QueryHandler.checkDryRun(p, "VpcId");
        VpcEncryptionControl created = controls.create(region, Ec2QueryHandler.requiredParam(p, "VpcId"), tags);
        return control("CreateVpcEncryptionControl", created.inState("creating"), tags);
    }

    /** A dry run answers before the values are read, as AWS answered it with a value outside the enum. */
    Response modify(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpcEncryptionControlId");
        return control("ModifyVpcEncryptionControl", controls.modify(region,
                Ec2QueryHandler.requiredParam(p, "VpcEncryptionControlId"),
                settings(p, "", VpcEncryptionExclusion::exclusionMember)), null);
    }

    Response delete(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpcEncryptionControlId");
        return control("DeleteVpcEncryptionControl", controls.delete(region,
                Ec2QueryHandler.requiredParam(p, "VpcEncryptionControlId")).inState("deleting"), null);
    }

    Response describe(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        List<Map.Entry<String, List<String>>> filters = getFiltersList(p);
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), FILTERS);
        PaginatedResult<VpcEncryptionControl> page = page(controls.describe(region,
                getList(p, "VpcEncryptionControlId"), getList(p, "VpcId")).stream()
                .filter(control -> filters.stream().allMatch(filter -> matches(region, control, filter.getKey(),
                        filter.getValue()))).toList(), VpcEncryptionControl::vpcEncryptionControlId, p);
        XmlBuilder xml = startResponse("DescribeVpcEncryptionControls").start("vpcEncryptionControlSet");
        for (VpcEncryptionControl control : page.items()) {
            xml.start("item");
            control(xml, control, ec2.resourceTags(region, control.vpcEncryptionControlId()));
            xml.end("item");
        }
        xml.end("vpcEncryptionControlSet");
        if (page.nextToken() != null) {
            xml.elem("nextToken", page.nextToken());
        }
        return endResponse(xml, "DescribeVpcEncryptionControls");
    }

    private boolean matches(String region, VpcEncryptionControl control, String filter, List<String> values) {
        return switch (filter) {
            case "mode" -> Ec2Service.matchesFilterValue(values, control.mode());
            case "state" -> Ec2Service.matchesFilterValue(values, control.state());
            case "vpc-encryption-control-id" ->
                    Ec2Service.matchesFilterValue(values, control.vpcEncryptionControlId());
            case "vpc-id" -> Ec2Service.matchesFilterValue(values, control.vpcId());
            default -> Ec2Service.matchesTagFilter(ec2.resourceTags(region, control.vpcEncryptionControlId()), filter,
                    values, Ec2Service::matchesFilterValue);
        };
    }

    Response describeAccount(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        return account("DescribeAccountVpcEncryptionControl", controls.accountControl(region));
    }

    Response modifyAccount(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p);
        return account("ModifyAccountVpcEncryptionControl",
                controls.modifyAccount(region, settings(p, "", VpcEncryptionExclusion::member)));
    }

    private Response account(String action, AccountVpcEncryptionControl control) {
        XmlBuilder xml = startResponse(action).start("accountVpcEncryptionControl");
        xml.start("exclusions");
        for (VpcEncryptionExclusion exclusion : VpcEncryptionExclusion.values()) {
            xml.elem(exclusion.element(), exclusion.stateIn(control.exclusions()));
        }
        xml.end("exclusions");
        if (control.lastUpdateTimestamp() != null) {
            xml.elem("lastUpdateTimestamp", time.apply(control.lastUpdateTimestamp()));
        }
        xml.elem("managedBy", "account").elem("mode", control.mode()).elem("state", control.state())
                .end("accountVpcEncryptionControl");
        return endResponse(xml, action);
    }

    /**
     * Every answer has a token, the last page's too, and a request with it answers what has been added after that page:
     * AWS gives one with the empty list of a new VPC.
     */
    Response blockers(MultivaluedMap<String, String> p, String region) {
        Ec2QueryHandler.checkDryRun(p, "VpcId");
        PaginatedResult<VpcEncryptionBlocker> page = page(controls.blockers(region,
                Ec2QueryHandler.requiredParam(p, "VpcId")), VpcEncryptionBlocker::id, p);
        String token = page.nextToken() != null ? page.nextToken()
                : page.items().isEmpty() && isSet(p.getFirst("NextToken")) ? p.getFirst("NextToken")
                : Base64Url.encode(TOKENS + ":" + (page.items().isEmpty() ? "" : page.items().getLast().id()));
        XmlBuilder xml = startResponse("GetVpcResourcesBlockingEncryptionEnforcement")
                .start("nonCompliantResourceSet");
        for (VpcEncryptionBlocker blocker : page.items()) {
            xml.start("item").elem("description", blocker.description()).elem("id", blocker.id())
                    .elem("isExcludable", String.valueOf(blocker.isExcludable())).elem("type", blocker.type())
                    .end("item");
        }
        xml.end("nonCompliantResourceSet").elem("nextToken", token);
        return endResponse(xml, "GetVpcResourcesBlockingEncryptionEnforcement");
    }

    /** What CreateVpc's {@code VpcEncryptionControl} asks for, or null for a request without one. */
    static Settings ofNewVpc(MultivaluedMap<String, String> p) {
        if (!anyParamStartsWith(p, VPC_MEMBER)) {
            return null;
        }
        Settings settings = settings(p, VPC_MEMBER, VpcEncryptionExclusion::exclusionMember);
        Ec2VpcEncryptionControlService.requireValidForNewVpc(settings);
        return settings;
    }

    private static Settings settings(MultivaluedMap<String, String> p, String prefix,
                                     Function<VpcEncryptionExclusion, String> member) {
        Map<VpcEncryptionExclusion, String> exclusions = new EnumMap<>(VpcEncryptionExclusion.class);
        for (VpcEncryptionExclusion exclusion : VpcEncryptionExclusion.values()) {
            String value = p.getFirst(prefix + member.apply(exclusion));
            if (value != null) {
                exclusions.put(exclusion, value);
            }
        }
        return new Settings(p.getFirst(prefix + "Mode"), exclusions);
    }

    /** A VPC's {@code encryptionControl}, empty for a VPC without one. */
    String ofVpcXml(String region, String vpcId) {
        return controls.ofVpc(region, vpcId).map(control -> {
            XmlBuilder xml = new XmlBuilder().start("encryptionControl");
            control(xml, control, null);
            return xml.end("encryptionControl").build();
        }).orElse("");
    }

    private static Response control(String action, VpcEncryptionControl control, List<Tag> tags) {
        XmlBuilder xml = startResponse(action).start("vpcEncryptionControl");
        control(xml, control, tags);
        return endResponse(xml.end("vpcEncryptionControl"), action);
    }

    /** {@code tags} is null in the answers AWS gives without a {@code tagSet}. */
    private static void control(XmlBuilder xml, VpcEncryptionControl control, List<Tag> tags) {
        xml.elem("mode", control.mode());
        if (control.isEnforced()) {
            xml.start("resourceExclusions");
            for (VpcEncryptionExclusion exclusion : VpcEncryptionExclusion.values()) {
                xml.start(exclusion.element()).elem("state", exclusion.stateIn(control.exclusions()))
                        .elem("stateMessage", VpcEncryptionControl.SUCCEEDED).end(exclusion.element());
            }
            xml.end("resourceExclusions");
        }
        xml.elem("state", control.state()).elem("stateMessage", control.stateMessage());
        if (tags != null) {
            xml.raw(tagSetXml(tags));
        }
        xml.elem("vpcEncryptionControlId", control.vpcEncryptionControlId()).elem("vpcId", control.vpcId());
    }

    private static <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursor,
                                               MultivaluedMap<String, String> p) {
        Integer size = Ec2QueryProtocol.intParam(p, "MaxResults");
        if (size != null && (size < MIN_PAGE || size > MAX_PAGE)) {
            throw new AwsException("InvalidParameterValue",
                    "Value (" + size + ") for parameter MaxResults is invalid", 400);
        }
        return Pagination.paginate(all, cursor, size == null ? MAX_PAGE : size, p.getFirst("NextToken"), TOKENS,
                token -> new AwsException("InvalidParameterValue", "Invalid NextToken", 400));
    }
}
