package io.floci.aws.services.account;

import io.floci.aws.core.common.ApplicationLoaderThreads;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.DelayedTaskScheduler;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.services.account.model.AccountRegion;
import io.floci.aws.services.account.model.AccountRegionTransition;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/** Account-wide Region state within the request's partition, independent of its signing Region. */
@ApplicationScoped
public class AccountRegionService implements Resettable {
    /** A local emulator schedule, not an AWS completion-time guarantee. */
    private static final long TRANSITION_MILLIS = 500;
    private static final int MAX_REGIONS_PER_PAGE = 50;
    private static final Executor COMPLETION_THREADS =
            ApplicationLoaderThreads.virtual(AccountRegionService.class, "account-region-completion");

    private final AccountRegions accountRegions;
    private final AccountService accounts;
    private final RegionResolver regions;
    private final AccountEventPublisher events;
    private final Clock clock;
    private final DelayedTaskScheduler scheduler;
    /** The event of each change that has not completed, by the change's revision. */
    private final Map<String, Runnable> completions = new HashMap<>();
    private SignedMarkers markers = new SignedMarkers(1000);
    private boolean resetting;

    @Inject
    public AccountRegionService(AccountRegions accountRegions, AccountService accounts, RegionResolver regions,
                                AccountEventPublisher events, Clock clock) {
        this(accountRegions, accounts, regions, events, clock, (task, delayMillis) -> CompletableFuture
                .delayedExecutor(delayMillis, TimeUnit.MILLISECONDS, COMPLETION_THREADS).execute(task));
    }

    AccountRegionService(AccountRegions accountRegions, AccountService accounts, RegionResolver regions,
                         AccountEventPublisher events, Clock clock, DelayedTaskScheduler scheduler) {
        this.accountRegions = accountRegions;
        this.accounts = accounts;
        this.regions = regions;
        this.events = events;
        this.clock = clock;
        this.scheduler = scheduler;
    }

    public synchronized PaginatedResult<AccountRegion> listRegions(String caller, JsonNode request) {
        admit("ListRegions", request);
        String owner = accounts.resolveRegionTargetAccount(caller, request);
        String partition = regions.getPartition();
        int size = request.hasNonNull("MaxResults") ? request.get("MaxResults").intValue() : MAX_REGIONS_PER_PAGE;
        String token = request.hasNonNull("NextToken") ? request.get("NextToken").textValue() : null;
        Set<String> filters = new TreeSet<>();
        request.path("RegionOptStatusContains").forEach(status -> filters.add(status.textValue()));
        List<AccountRegion> selected = new ArrayList<>();
        StringBuilder scope = new StringBuilder(owner).append('/').append(partition)
                .append('/').append(size).append('/').append(filters);
        long now = clock.millis();
        for (AwsPartition.Region region : catalog(partition)) {
            AccountRegionTransition transition = accountRegions.transition(owner, partition, region);
            String status = AccountRegions.status(region, transition, now);
            scope.append('/').append(region.id()).append(':').append(status);
            if (transition != null) {
                scope.append(':').append(transition.revision()).append(':').append(transition.deadlineMillis());
            }
            if (filters.isEmpty() || filters.contains(status)) {
                selected.add(new AccountRegion(region.id(), status));
            }
        }
        return Pagination.slice(selected, AccountRegion::regionName, size,
                token == null || token.isEmpty() ? null : token, markers, scope.toString(),
                ignored -> validation("Invalid NextToken."));
    }

    public synchronized AccountRegion getRegionOptStatus(String caller, JsonNode request) {
        admit("GetRegionOptStatus", request);
        String owner = accounts.resolveRegionTargetAccount(caller, request);
        String partition = regions.getPartition();
        AwsPartition.Region region = target(partition, request);
        return new AccountRegion(region.id(), AccountRegions.status(region,
                accountRegions.transition(owner, partition, region), clock.millis()));
    }

    public synchronized void enableRegion(String caller, JsonNode request) {
        change("EnableRegion", caller, request, AccountRegions.ENABLED);
    }

    public synchronized void disableRegion(String caller, JsonNode request) {
        change("DisableRegion", caller, request, AccountRegions.DISABLED);
    }

    private void change(String operation, String caller, JsonNode request, String terminalStatus) {
        admit(operation, request);
        String owner = accounts.resolveRegionTargetAccount(caller, request);
        String partition = regions.getPartition();
        AwsPartition.Region region = target(partition, request);
        if (!region.optIn()) {
            throw validation("A Region enabled by default cannot be enabled or disabled.");
        }
        long now = clock.millis();
        AccountRegionTransition prior = accountRegions.transition(owner, partition, region);
        String current = AccountRegions.status(region, prior, now);
        if (terminalStatus.equals(current)) {
            return;
        }
        if ("ENABLING".equals(current) || "DISABLING".equals(current)) {
            if (prior.terminalStatus().equals(terminalStatus)) {
                return;
            }
            throw new AwsException("ConflictException", "The Region has a transition in progress.", 409);
        }
        AccountRegionTransition next = new AccountRegionTransition(owner, partition, region.id(),
                terminalStatus, now + TRANSITION_MILLIS, UUID.randomUUID().toString());
        accountRegions.store(next);
        if (prior != null) {
            complete(prior.revision());
        }
        // The user guide: one event when the process starts, and one when it completes.
        events.regionStatusChanged(caller, owner, partition, region.id(), AccountRegions.startedStatus(terminalStatus));
        completions.put(next.revision(),
                () -> events.regionStatusChanged(caller, owner, partition, region.id(), terminalStatus));
        scheduler.schedule(() -> complete(next.revision()), TRANSITION_MILLIS);
    }

    /** Sends the event of a completed change once, before the events of the Region's next change. */
    private synchronized void complete(String revision) {
        Runnable completion = completions.remove(revision);
        if (completion != null) {
            completion.run();
        }
    }

    private void admit(String operation, JsonNode request) {
        if (resetting) {
            throw new AwsException("InternalServerException", "Account Region state is being reset.", 500);
        }
        if (request == null || !request.isObject()) {
            throw new AwsException("SerializationException", "The request must be a JSON object.", 400);
        }
        AccountRequestShapes.check(operation, request);
    }

    private static AwsPartition.Region target(String partition, JsonNode request) {
        String name = request.get("RegionName").textValue();
        return catalog(partition).stream().filter(region -> region.id().equals(name)).findFirst()
                .orElseThrow(() -> validation("The specified Region is not in this account's partition."));
    }

    private static List<AwsPartition.Region> catalog(String partition) {
        return AwsPartitions.byId(partition).regions().stream()
                .sorted(Comparator.comparing(AwsPartition.Region::id)).toList();
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    @Override
    public synchronized void beforeReset() {
        resetting = true;
    }

    @Override
    public synchronized void clear() {
        accountRegions.clear();
        completions.clear();
        markers = new SignedMarkers(1000);
    }

    @Override
    public synchronized void afterReset() {
        resetting = false;
    }
}
