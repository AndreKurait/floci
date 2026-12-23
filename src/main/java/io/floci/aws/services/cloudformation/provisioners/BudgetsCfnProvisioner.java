package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.budgets.BudgetsJsonHandler;
import io.floci.aws.services.budgets.BudgetsResourceType;
import io.floci.aws.services.budgets.BudgetsService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions budgets and the actions that a budget's threshold starts. Budgets are the account's, not a Region's. */
@ApplicationScoped
public class BudgetsCfnProvisioner extends ApiCfnLifecycle {

    private static final String BUDGET = "AWS::Budgets::Budget";
    private static final String ACTION = "AWS::Budgets::BudgetsAction";
    private static final int NAME_MAX = 100;

    private final BudgetsService budgets;
    private final BudgetsJsonHandler handler;
    private final RegionResolver regionResolver;

    @Inject
    public BudgetsCfnProvisioner(BudgetsService budgets, BudgetsJsonHandler handler, RegionResolver regionResolver) {
        this.budgets = budgets;
        this.handler = handler;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BUDGET, ACTION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "ResourceTags");
        switch (r.getResourceType()) {
            case BUDGET -> budget(r, values, tags, creates, ctx);
            case ACTION -> action(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void budget(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        ObjectNode budget = requested(structure(values, "Budget"));
        if (creates) {
            String declared = text(budget, "BudgetName");
            String name = declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
            ObjectNode request = take(values, "NotificationsWithSubscribers");
            request.set("Budget", budget.put("BudgetName", name));
            create(BUDGET, name, withTags(request, tags), ctx.region());
            r.setPhysicalId(name);
        } else {
            ObjectNode request = MAPPER.createObjectNode();
            request.set("NewBudget", budget.put("BudgetName", r.getPhysicalId()));
            change(r, arn(r.getPhysicalId()), tags, ctx, () -> call("UpdateBudget", request, ctx.region()));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    /** The budget as its API takes it: amounts as text, times as epoch seconds. */
    private static ObjectNode requested(ObjectNode budget) {
        amountAsText(budget.path("BudgetLimit"));
        budget.path("PlannedBudgetLimits").forEach(BudgetsCfnProvisioner::amountAsText);
        if (budget.path("TimePeriod") instanceof ObjectNode period) {
            for (String end : List.of("Start", "End")) {
                Long seconds = epochSeconds(text(period, end));
                if (seconds != null) {
                    period.put(end, seconds);
                }
            }
        }
        return budget;
    }

    private static void amountAsText(JsonNode spend) {
        if (spend instanceof ObjectNode limit && limit.path("Amount").isNumber()) {
            limit.put("Amount", JsonNodes.asText(limit.get("Amount")));
        }
    }

    private static Long epochSeconds(String time) {
        if (time == null) {
            return null;
        }
        try {
            return time.matches("\\d+") ? Long.parseLong(time) : OffsetDateTime.parse(time).toEpochSecond();
        } catch (DateTimeParseException | NumberFormatException unreadable) {
            throw new AwsException("InvalidParameterException", "The time " + time
                    + " of a budget's TimePeriod is neither in epoch seconds nor in ISO 8601 form.", 400);
        }
    }

    private void action(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        ObjectNode request = take(values, "NotificationType", "ExecutionRoleArn", "ApprovalModel", "Definition");
        ObjectNode threshold = structure(values, "ActionThreshold");
        rename(threshold, "Value", "ActionThresholdValue");
        rename(threshold, "Type", "ActionThresholdType");
        request.set("ActionThreshold", threshold);
        ArrayNode subscribers = request.putArray("Subscribers");
        values.path("Subscribers").forEach(declared -> {
            ObjectNode subscriber = (ObjectNode) declared.deepCopy();
            rename(subscriber, "Type", "SubscriptionType");
            subscribers.add(subscriber);
        });
        if (request.path("Definition").path("SsmActionDefinition") instanceof ObjectNode ssm) {
            rename(ssm, "Subtype", "ActionSubType");
        }
        if (creates) {
            String budget = text(values, "BudgetName");
            request.put("BudgetName", budget).put("ActionType", text(values, "ActionType"));
            if (!request.has("ApprovalModel")) {
                // The API needs one; without a person's approval an action runs only when the template says so.
                request.put("ApprovalModel", "MANUAL");
            }
            JsonNode created = (JsonNode) call("CreateBudgetAction", withTags(request, tags), ctx.region());
            r.setPhysicalId(text(created, "ActionId") + "|" + budget);
        } else {
            request.setAll(named(ACTION, r.getPhysicalId()));
            change(r, arn(r.getPhysicalId()), tags, ctx, () -> call("UpdateBudgetAction", request, ctx.region()));
        }
        r.getAttributes().put("ActionId", text(named(ACTION, r.getPhysicalId()), "ActionId"));
    }

    /** The members of a request that name the budget or the action. */
    private static ObjectNode named(String resourceType, String physicalId) {
        ObjectNode request = MAPPER.createObjectNode();
        if (BUDGET.equals(resourceType)) {
            return request.put("BudgetName", physicalId);
        }
        String[] parts = physicalId.split("\\|", 2);
        return request.put("ActionId", parts[0]).put("BudgetName", parts[1]);
    }

    private String arn(String physicalId) {
        String[] parts = physicalId.split("\\|", 2);
        String resource = parts.length == 1 ? BudgetsResourceType.BUDGET.prefix() + parts[0]
                : BudgetsResourceType.BUDGET.prefix() + parts[1] + BudgetsResourceType.ACTION.prefix() + parts[0];
        return regionResolver.buildGlobalArn("budgets", regionResolver.getAccountId(), resource);
    }

    private static ObjectNode withTags(ObjectNode request, Map<String, String> tags) {
        if (!tags.isEmpty()) {
            ArrayNode list = request.putArray("ResourceTags");
            tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        }
        return request;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode request = named(resourceType, physicalId).put("AccountId", regionResolver.getAccountId());
        return BUDGET.equals(resourceType) ? budgets.describeBudget(request).getBudget()
                : budgets.describeBudgetAction(request).getAction();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (BUDGET.equals(resourceType)) {
            ObjectNode request = MAPPER.createObjectNode();
            request.set("NewBudget", held);
            call("UpdateBudget", request, region);
        } else {
            call("UpdateBudgetAction", take(held, "ActionId", "BudgetName", "NotificationType", "ActionThreshold",
                    "Definition", "ExecutionRoleArn", "ApprovalModel", "Subscribers"), region);
        }
    }

    /**
     * Each request names the account, but for those of tags, whose ARN does. The API calls {@code BudgetAction} what the
     * type calls {@code BudgetsAction}.
     */
    @Override
    Object send(String action, JsonNode request, String region) {
        String account = regionResolver.getAccountId();
        ObjectNode sent = (ObjectNode) request.deepCopy();
        if (!sent.has("ResourceARN")) {
            sent.put("AccountId", account);
        }
        return handler.handle(action.replace("BudgetsAction", "BudgetAction"), sent, account).getEntity();
    }

    @Override
    String malformedCode() {
        return "InvalidParameterException";
    }

    @Override
    boolean taken(AwsException refused) {
        return "DuplicateRecordException".equals(refused.getErrorCode());
    }

    @Override
    boolean gone(AwsException refused) {
        return "NotFoundException".equals(refused.getErrorCode());
    }

    @Override
    ObjectNode deletion(String resourceType, String physicalId) {
        return named(resourceType, physicalId);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return budgets.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        call("TagResource", withTags(MAPPER.createObjectNode().put("ResourceARN", arn), tags), region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceARN", arn);
        keys.forEach(request.putArray("ResourceTagKeys")::add);
        call("UntagResource", request, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
