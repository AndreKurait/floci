package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CrossAccountPassRoles;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.scheduler.model.SageMakerPipelineParameters;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleGroup;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

@ApplicationScoped
public class SchedulerService implements StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(SchedulerService.class);

    // AWS EventBridge Scheduler name constraints: [0-9a-zA-Z-_.]+, 1-64 chars.
    private static final Pattern NAME_PATTERN = Pattern.compile("[0-9a-zA-Z\\-_.]{1,64}");
    static final String DEFAULT_GROUP = "default";
    private static final String GROUP_RESOURCE = SchedulerResourceType.SCHEDULE_GROUP.prefix();
    // ListScheduleGroups and ListSchedules model MaxResults as 1-100 and NextToken as 1-2048 chars.
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_TOKEN_LENGTH = 2048;

    private final StorageBackend<String, ScheduleGroup> groupStore;
    private final StorageBackend<String, Schedule> scheduleStore;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Function<Schedule, Optional<String>> assumeRefusal;
    private final ScheduleKeys keys;

    @Inject
    public SchedulerService(StorageFactory storageFactory, RegionResolver regionResolver,
                            SchedulerExecutionRole executionRole, ScheduleKeys keys) {
        this(
                storageFactory.create("scheduler", "scheduler-groups.json",
                        new TypeReference<Map<String, ScheduleGroup>>() {}),
                storageFactory.create("scheduler", "scheduler-schedules.json",
                        new TypeReference<Map<String, Schedule>>() {}),
                regionResolver,
                Clock.systemUTC(),
                Objects.requireNonNull(executionRole, "executionRole")::assumeRefusal,
                Objects.requireNonNull(keys, "keys")
        );
    }

    SchedulerService(StorageBackend<String, ScheduleGroup> groupStore,
                     StorageBackend<String, Schedule> scheduleStore,
                     RegionResolver regionResolver,
                     SchedulerExecutionRole executionRole) {
        this(groupStore, scheduleStore, regionResolver, Clock.systemUTC(), executionRole);
    }

    /** Package-private so tests can stamp groups and schedules on a clock they control. */
    SchedulerService(StorageBackend<String, ScheduleGroup> groupStore,
                     StorageBackend<String, Schedule> scheduleStore,
                     RegionResolver regionResolver,
                     Clock clock,
                     SchedulerExecutionRole executionRole) {
        this(groupStore, scheduleStore, regionResolver, clock,
                Objects.requireNonNull(executionRole, "executionRole")::assumeRefusal);
    }

    SchedulerService(StorageBackend<String, ScheduleGroup> groupStore,
                     StorageBackend<String, Schedule> scheduleStore,
                     RegionResolver regionResolver,
                     Clock clock,
                     Function<Schedule, Optional<String>> assumeRefusal) {
        this(groupStore, scheduleStore, regionResolver, clock, assumeRefusal, null);
    }

    /** Without {@code keys} no schedule can name a customer managed key. */
    private SchedulerService(StorageBackend<String, ScheduleGroup> groupStore,
                             StorageBackend<String, Schedule> scheduleStore,
                             RegionResolver regionResolver,
                             Clock clock,
                             Function<Schedule, Optional<String>> assumeRefusal,
                             ScheduleKeys keys) {
        this.groupStore = groupStore;
        this.scheduleStore = scheduleStore;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.assumeRefusal = assumeRefusal;
        this.keys = keys;
    }

    // ──────────────────────────── IAM lookups ────────────────────────────

    @Override
    public String namespace() {
        return "scheduler";
    }

    /** Scheduler mints no part of an ARN a request names, so there is nothing to look up by name. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The schedule group Scheduler acts on for a request naming none, {@code default}, which every account has in
     * every Region. Reads only: the group is not stored until a request uses it.
     */
    @Override
    public Optional<String> findDefault(String type, String region) {
        return SchedulerResourceType.SCHEDULE_GROUP.stem().equals(type) ? Optional.of(buildGroupArn(region, DEFAULT_GROUP)) : Optional.empty();
    }

    /**
     * The tags of the schedule group stored under {@code arn}, in the account and Region the ARN names, by key, which
     * IAM gives a resource-tag condition; empty when there is none, the default group before a request stores it among
     * them. Reads that one group's entry, a pre-multi-account one of the default account in place, and matches it on
     * the whole ARN, leaving it as it is.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "scheduler")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith(GROUP_RESOURCE)) {
            return Map.of();
        }
        String key = groupKey(parsed.region(), parsed.resource().substring(GROUP_RESOURCE.length()));
        String account = parsed.accountId();
        Optional<ScheduleGroup> group = groupStore instanceof AccountAwareStorageBackend<ScheduleGroup> aware
                ? aware.getForAccount(account, key).or(() -> aware.getLegacyForAccount(account, key))
                : groupStore.get(key);
        return group.filter(stored -> arn.equals(stored.getArn()))
                .<Map<String, String>>map(stored -> Map.copyOf(stored.getTags()))
                .orElse(Map.of());
    }

    // ──────────────────────────── Schedule Groups ────────────────────────────

    public ScheduleGroup getOrCreateDefaultGroup(String region) {
        String key = groupKey(region, DEFAULT_GROUP);
        return groupStore.get(key).orElseGet(() -> {
            Instant now = clock.instant();
            ScheduleGroup group = new ScheduleGroup(
                    DEFAULT_GROUP,
                    buildGroupArn(region, DEFAULT_GROUP),
                    "ACTIVE",
                    now,
                    now
            );
            groupStore.put(key, group);
            return group;
        });
    }

    public ScheduleGroup createScheduleGroup(String name, Map<String, String> tags, String region) {
        validateName(name);
        if (DEFAULT_GROUP.equals(name)) {
            throw defaultGroupIsFixed();
        }
        String key = groupKey(region, name);
        if (groupStore.get(key).isPresent()) {
            throw new AwsException("ConflictException", "Schedule group " + name + " already exists.", 409);
        }
        Instant now = clock.instant();
        ScheduleGroup group = new ScheduleGroup(
                name,
                buildGroupArn(region, name),
                "ACTIVE",
                now,
                now
        );
        if (tags != null) {
            group.getTags().putAll(tags);
        }
        groupStore.put(key, group);
        LOG.infov("Created schedule group: {0} in region {1}", name, region);
        return group;
    }

    public ScheduleGroup getScheduleGroup(String name, String region) {
        String effectiveName = (name == null || name.isBlank()) ? DEFAULT_GROUP : name;
        if (DEFAULT_GROUP.equals(effectiveName)) {
            return getOrCreateDefaultGroup(region);
        }
        validateName(effectiveName);
        return groupStore.get(groupKey(region, effectiveName))
                .orElseThrow(() -> groupNotFound(effectiveName));
    }

    /** Synchronized with {@link #recordFire}, so a fire recorded during the cascade cannot restore a schedule. */
    public synchronized void deleteScheduleGroup(String name, String region) {
        validateName(name);
        if (DEFAULT_GROUP.equals(name)) {
            throw defaultGroupIsFixed();
        }
        String key = groupKey(region, name);
        groupStore.get(key).orElseThrow(() -> groupNotFound(name));

        // Cascade-delete all schedules in this group (matches AWS behavior)
        String schedulePrefix = "schedule:" + region + ":" + name + ":";
        List<String> orphanKeys = scheduleStore.scan(k -> k.startsWith(schedulePrefix))
                .stream()
                .map(s -> scheduleKey(region, name, s.getName()))
                .toList();
        orphanKeys.forEach(scheduleStore::delete);

        groupStore.delete(key);
        LOG.infov("Deleted schedule group: {0} (removed {1} schedules)", name, orphanKeys.size());
    }

    public Map<String, String> getScheduleGroupTags(String name, String region) {
        ScheduleGroup group = getScheduleGroup(name, region);
        return Map.copyOf(group.getTags());
    }

    public synchronized void tagScheduleGroup(String name, String region, Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        // The service monitor, which the group's delete, the schedules' writes and recordFire take: the group is read
        // and stored under it, so a delete cannot fall between the read and the store and have the group put back, and
        // a store that refuses the write gives the group its old tags and modification date back.
        ScheduleGroup group = getScheduleGroup(name, region);
        retag(group, region, TagCommits.with(group.getTags(), tags));
    }

    public synchronized void untagScheduleGroup(String name, String region, List<String> tagKeys) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            return;
        }
        ScheduleGroup group = getScheduleGroup(name, region);
        retag(group, region, TagCommits.without(group.getTags(), tagKeys));
    }

    private void retag(ScheduleGroup group, String region, Map<String, String> updated) {
        Map<String, String> previous = group.getTags();
        Instant previousModification = group.getLastModificationDate();
        group.setTags(updated);
        group.setLastModificationDate(clock.instant());
        TagCommits.put(groupStore, groupKey(region, group.getName()), group, previous, restored -> {
            group.setTags(restored);
            group.setLastModificationDate(previousModification);
        });
    }

    public List<ScheduleGroup> listScheduleGroups(String namePrefix, String region) {
        getOrCreateDefaultGroup(region);
        String storagePrefix = "group:" + region + ":";
        return groupStore.scan(k -> {
            if (!k.startsWith(storagePrefix)) {
                return false;
            }
            if (namePrefix == null || namePrefix.isBlank()) {
                return true;
            }
            String groupName = k.substring(storagePrefix.length());
            return groupName.startsWith(namePrefix);
        });
    }

    public PaginatedResult<ScheduleGroup> listScheduleGroups(String namePrefix, Integer maxResults,
                                                             String nextToken, String region) {
        return Pagination.paginate(listScheduleGroups(namePrefix, region), ScheduleGroup::getName,
                maxResults, nextToken, MAX_PAGE_SIZE, MAX_PAGE_SIZE, MAX_TOKEN_LENGTH,
                "ValidationException", pageNamespace("ListScheduleGroups", region), true);
    }

    // ──────────────────────────── Schedules ────────────────────────────

    /** {@link #createSchedule(ScheduleRequest, String, Caller)} for nobody, who may use no key under enforcement. */
    public Schedule createSchedule(ScheduleRequest req, String region) {
        return createSchedule(req, region, null);
    }

    /**
     * Creates a schedule for {@code caller}, whom Scheduler makes its requests to AWS KMS as for a customer managed key
     * ({@link ScheduleKeys}). With IAM enforcement on, a null one is refused such a key.
     */
    public synchronized Schedule createSchedule(ScheduleRequest req, String region, Caller caller) {
        validateScheduleRequest(req, region, "CreateSchedule", null);
        String effectiveGroup = Objects.requireNonNullElse(req.getGroupName(), DEFAULT_GROUP);
        getScheduleGroup(effectiveGroup, region); // verify group exists
        requireNoNullPipelineParameter(req.getTarget());
        validateExpression(req);

        Schedule schedule = new Schedule();
        schedule.setName(req.getName());
        schedule.setArn(buildScheduleArn(region, effectiveGroup, req.getName()));
        schedule.setGroupName(effectiveGroup);
        schedule.setState(req.getState() != null ? req.getState() : "ENABLED");
        schedule.setScheduleExpression(req.getScheduleExpression());
        schedule.setScheduleExpressionTimezone(req.getScheduleExpressionTimezone());
        schedule.setFlexibleTimeWindow(req.getFlexibleTimeWindow());
        schedule.setTarget(req.getTarget());
        schedule.setDescription(req.getDescription());
        schedule.setActionAfterCompletion(req.getActionAfterCompletion());
        schedule.setStartDate(req.getStartDate());
        schedule.setEndDate(req.getEndDate());
        schedule.setKmsKeyArn(req.getKmsKeyArn());
        schedule.setAccountId(regionResolver.getAccountId());
        requireRoleSchedulerCanAssume(schedule);
        requireEncryption(ScheduleKeys.CREATE, schedule, caller);

        String key = scheduleKey(region, effectiveGroup, req.getName());
        if (scheduleStore.get(key).isPresent()) {
            throw new AwsException("ConflictException", "Schedule " + req.getName() + " already exists.", 409);
        }

        Instant now = clock.instant();
        schedule.setCreationDate(now);
        schedule.setLastModificationDate(now);
        scheduleStore.put(key, schedule);
        LOG.infov("Created schedule: {0} in group {1}, region {2}", req.getName(), effectiveGroup, region);
        return schedule;
    }

    /** The stored schedule, for Floci itself: nobody is asked for its key. */
    public Schedule getSchedule(String name, String groupName, String region) {
        validateName(name);
        return requireSchedule(name, resolveAndValidateGroup(groupName), region);
    }

    /** GetSchedule for {@code caller}, whom Scheduler decrypts the payload as ({@link ScheduleKeys}). */
    public Schedule getSchedule(String name, String groupName, String region, Caller caller) {
        Schedule schedule = getSchedule(name, groupName, region);
        if (schedule.getKmsKeyArn() != null) {
            keys.requireDecryption(schedule, caller);
        }
        return schedule;
    }

    /** {@link #updateSchedule(ScheduleRequest, String, Caller)} for nobody, who may use no key under enforcement. */
    public Schedule updateSchedule(ScheduleRequest req, String region) {
        return updateSchedule(req, region, null);
    }

    /** Updates a schedule for {@code caller}, who is checked as {@link #createSchedule} checks who creates it. */
    public synchronized Schedule updateSchedule(ScheduleRequest req, String region, Caller caller) {
        return update(req, region, true, caller);
    }

    /**
     * Updates a schedule without asking whether its role is of this account and can still be assumed. Only the
     * CloudFormation provisioner uses it, to pause a schedule it holds or to put back what it held: the role there
     * is the one the schedule already had, and a role that is not accepted any more, or whose trust changed since,
     * must not keep a stack from pausing or rolling back. So is its customer managed key, which nobody is asked for
     * either.
     */
    public synchronized Schedule updateScheduleWithoutRoleCheck(ScheduleRequest req, String region) {
        return update(req, region, false, null);
    }

    private Schedule update(ScheduleRequest req, String region, boolean checked, Caller caller) {
        String effectiveGroup = Objects.requireNonNullElse(req.getGroupName(), DEFAULT_GROUP);
        Target stored = checked ? scheduleStore.get(scheduleKey(region, effectiveGroup, req.getName()))
                .map(Schedule::getTarget).orElse(null) : req.getTarget();
        validateScheduleRequest(req, region, checked ? "UpdateSchedule" : null, stored);
        Schedule existing = requireSchedule(req.getName(), effectiveGroup, region);
        requireNoNullPipelineParameter(req.getTarget());
        validateExpression(req);

        Instant now = clock.instant();
        Schedule updated = new Schedule();
        updated.setName(req.getName());
        updated.setArn(existing.getArn());
        updated.setAccountId(existing.getAccountId());
        updated.setGroupName(effectiveGroup);
        updated.setState(req.getState() != null ? req.getState() : "ENABLED");
        updated.setScheduleExpression(req.getScheduleExpression());
        updated.setScheduleExpressionTimezone(req.getScheduleExpressionTimezone());
        updated.setFlexibleTimeWindow(req.getFlexibleTimeWindow());
        updated.setTarget(req.getTarget());
        updated.setDescription(req.getDescription());
        updated.setActionAfterCompletion(req.getActionAfterCompletion());
        updated.setStartDate(req.getStartDate());
        updated.setEndDate(req.getEndDate());
        updated.setKmsKeyArn(req.getKmsKeyArn());
        updated.setCreationDate(existing.getCreationDate());
        updated.setLastModificationDate(now);
        updated.setLastFiredAt(existing.getLastFiredAt());

        // AWS checks the role of an update only when the update names another one. A stored schedule without a target
        // holds no role, so the one an update names is checked.
        if (checked && (existing.getTarget() == null
                || !Objects.equals(existing.getTarget().getRoleArn(), updated.getTarget().getRoleArn()))) {
            requireRoleSchedulerCanAssume(updated);
        }
        // Each update encrypts its payload, so the key is checked though the schedule had it already.
        if (checked) {
            requireEncryption(ScheduleKeys.UPDATE, updated, caller);
        }
        scheduleStore.put(scheduleKey(region, effectiveGroup, req.getName()), updated);
        LOG.infov("Updated schedule: {0} in group {1}", req.getName(), effectiveGroup);
        return updated;
    }

    public synchronized void deleteSchedule(String name, String groupName, String region) {
        validateName(name);
        String effectiveGroup = resolveAndValidateGroup(groupName);
        requireSchedule(name, effectiveGroup, region);
        scheduleStore.delete(scheduleKey(region, effectiveGroup, name));
        LOG.infov("Deleted schedule: {0} in group {1}", name, effectiveGroup);
    }

    /**
     * Return every persisted schedule across all regions, groups, and accounts.
     * Used by {@link ScheduleDispatcher} to evaluate due schedules; other callers
     * should prefer {@link #listSchedules}.
     */
    public List<Schedule> listAllSchedules() {
        if (scheduleStore instanceof AccountAwareStorageBackend<Schedule> aware) {
            return aware.scanAllAccounts();
        }
        return scheduleStore.scan(k -> k.startsWith("schedule:"));
    }

    /**
     * Records in the stored schedule that the dispatcher fired it at {@code firedAt}. Synchronized
     * with update and delete, so it never writes back a stale copy over an update, and a schedule
     * deleted meanwhile, or deleted and created again under the same name, is left as it is.
     */
    public synchronized void recordFire(Schedule schedule, String region, Instant firedAt) {
        String key = scheduleKey(region, schedule.getGroupName(), schedule.getName());
        AccountAwareStorageBackend.getInAccount(scheduleStore, schedule.getAccountId(), key)
                .filter(stored -> Objects.equals(stored.getArn(), schedule.getArn())
                        && Objects.equals(stored.getCreationDate(), schedule.getCreationDate()))
                .ifPresent(stored -> {
                    stored.setLastFiredAt(firedAt);
                    AccountAwareStorageBackend.putInAccount(scheduleStore, schedule.getAccountId(), key, stored);
                });
    }

    public synchronized void deleteScheduleForAccount(String accountId, String name, String groupName,
                                                      String region) {
        String effectiveGroup = resolveAndValidateGroup(groupName);
        String key = scheduleKey(region, effectiveGroup, name);
        if (scheduleStore instanceof AccountAwareStorageBackend<Schedule> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            scheduleStore.delete(key);
        }
        LOG.infov("Deleted schedule: {0} in group {1}", name, effectiveGroup);
    }

    public List<Schedule> listSchedules(String groupName, String namePrefix, String state, String region) {
        String storagePrefix;
        if (groupName != null && !groupName.isBlank()) {
            validateName(groupName);
            storagePrefix = "schedule:" + region + ":" + groupName + ":";
        } else {
            storagePrefix = "schedule:" + region + ":";
        }
        return scheduleStore.scan(k -> {
            if (!k.startsWith(storagePrefix)) {
                return false;
            }
            // Extract schedule name (last segment after the last colon)
            String scheduleName = k.substring(k.lastIndexOf(':') + 1);
            if (namePrefix != null && !namePrefix.isBlank() && !scheduleName.startsWith(namePrefix)) {
                return false;
            }
            return true;
        }).stream().filter(s -> {
            if (state != null && !state.isBlank()) {
                return state.equals(s.getState());
            }
            return true;
        }).toList();
    }

    public PaginatedResult<Schedule> listSchedules(String groupName, String namePrefix, String state,
                                                   Integer maxResults, String nextToken, String region) {
        PaginatedResult<Schedule> page = Pagination.paginate(listSchedules(groupName, namePrefix, state, region),
                schedule -> schedule.getGroupName() + ":" + schedule.getName(),
                maxResults, nextToken, MAX_PAGE_SIZE, MAX_PAGE_SIZE, MAX_TOKEN_LENGTH,
                "ValidationException", pageNamespace("ListSchedules", region), true);
        // AWS refuses a bad token before a missing group.
        getScheduleGroup(groupName, region);
        return page;
    }

    private String pageNamespace(String operation, String region) {
        return "scheduler:" + operation + ":" + regionResolver.getAccountId() + ":" + region;
    }

    // ──────────────────────────── Helpers ────────────────────────────

    public static boolean isValidName(String name) {
        return name != null && NAME_PATTERN.matcher(name).matches();
    }

    private void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "Name is required.", 400);
        }
        if (!isValidName(name)) {
            throw new AwsException("ValidationException",
                    "Name must match pattern [0-9a-zA-Z-_.]{1,64}: " + name, 400);
        }
    }

    private Schedule requireSchedule(String name, String group, String region) {
        getScheduleGroup(group, region);
        return scheduleStore.get(scheduleKey(region, group, name)).orElseThrow(() -> new AwsException(
                "ResourceNotFoundException", "Schedule " + name + " does not exist.", 404));
    }

    private static AwsException groupNotFound(String name) {
        return new AwsException("ResourceNotFoundException", "Schedule group " + name + " does not exist.", 404);
    }

    private static AwsException defaultGroupIsFixed() {
        return new AwsException("ValidationException",
                "This operation cannot be performed on schedule group " + DEFAULT_GROUP + ".", 400);
    }

    private String resolveAndValidateGroup(String groupName) {
        if (groupName == null || groupName.isBlank()) {
            return DEFAULT_GROUP;
        }
        validateName(groupName);
        return groupName;
    }

    /**
     * The checks of a schedule request for {@code operation}, whichever way it comes: a request, a stack's provisioner
     * or a state machine's task. A null one doesn't ask whose the role is ({@link #updateScheduleWithoutRoleCheck}).
     * {@code stored} is the target the schedule has already, or null.
     */
    private void validateScheduleRequest(ScheduleRequest req, String region, String operation, Target stored) {
        SchedulerRequestShapes.checkConstraints(req);
        // A role of another account is refused after the checks of the request against the model.
        CrossAccountPassRoles.ordered(CrossAccountPassRoles.Passed.ROLE, "scheduler", operation,
                req.getTarget().getRoleArn(), regionResolver.getAccountId()).ifPresent(refusal -> {
                    throw refusal.exception();
                });
        String timezone = req.getScheduleExpressionTimezone();
        try {
            if (timezone != null) {
                ZoneId.of(timezone);
            }
        } catch (DateTimeException e) {
            throw new AwsException("ValidationException", "Invalid timezone " + timezone + ".", 400);
        }
        String targetArn = req.getTarget().getArn();
        String input = req.getTarget().getInput();
        if (AwsArnUtils.isArnFor(targetArn, "scheduler")) {
            UniversalTargetInput.requireValid(req.getTarget(), stored);
        } else {
            TemplatedTargetArn.requireValid(targetArn, region);
            TemplatedTargetInput.requireJson(targetArn, input);
            TemplatedTargetParameters.requireValid(req.getTarget());
            TemplatedTargetInput.requireTaskOverride(targetArn, input);
        }
        if (req.getTarget().getDeadLetterConfig() != null && req.getTarget().getDeadLetterConfig().getArn() == null) {
            throw TargetErrors.validation("'null' is not a valid dead-letter resource.");
        }
        String flexibleTimeWindowMode = req.getFlexibleTimeWindow().getMode();
        if ("FLEXIBLE".equals(flexibleTimeWindowMode)
                && req.getFlexibleTimeWindow().getMaximumWindowInMinutes() == null) {
            throw new AwsException("ValidationException",
                    "MaximumWindowInMinutes must be provided when FlexibleTimeWindowMode is set to FLEXIBLE.", 400);
        }
        if ("OFF".equals(flexibleTimeWindowMode)
                && req.getFlexibleTimeWindow().getMaximumWindowInMinutes() != null) {
            throw new AwsException("ValidationException",
                    "MaximumWindowInMinutes must not be provided when FlexibleTimeWindowMode is set to OFF.", 400);
        }
    }

    /** The model lets a null item pass, and AWS fails on it once it has looked up the group and the schedule. */
    private static void requireNoNullPipelineParameter(Target target) {
        SageMakerPipelineParameters parameters = target.getSageMakerPipelineParameters();
        if (parameters != null && parameters.pipelineParameterList().stream().anyMatch(Objects::isNull)) {
            throw new AwsException("InternalServerException",
                    "Unexpected error occurred while processing the request. Please try again.", 500);
        }
    }

    /** AWS looks up the group and the schedule before it reads the expression. */
    private static void validateExpression(ScheduleRequest req) {
        try {
            SchedulerExpressionParser.validate(req.getScheduleExpression(), req.getScheduleExpressionTimezone());
        } catch (IllegalArgumentException | DateTimeException | ArithmeticException e) {
            throw new AwsException("ValidationException",
                    "Invalid Schedule Expression " + req.getScheduleExpression() + ".", 400);
        }
    }

    /**
     * Refuses a schedule whose execution role Scheduler could not assume for it, before anything is stored or
     * changed: the role is of another partition, is missing, or its trust policy does not let Scheduler in for the
     * schedule's group ({@link SchedulerExecutionRole#assumeRefusal}, the question each delivery asks again). With
     * IAM enforcement off only the partition is checked, as many local setups name roles that do not exist.
     */
    private void requireRoleSchedulerCanAssume(Schedule schedule) {
        String partition = AwsArnUtils.parse(schedule.getArn()).partition();
        if (!partition.equals(AwsArnUtils.parse(schedule.getTarget().getRoleArn()).partition())) {
            throw new AwsException("ValidationException",
                    "The execution role you provide must belong to \"" + partition + "\" partition.", 400);
        }
        Optional<String> refusal = assumeRefusal.apply(schedule);
        if (refusal.isPresent()) {
            LOG.debugv("Schedule {0} names a role Scheduler cannot assume: {1}", schedule.getArn(), refusal.get());
            throw new AwsException("ValidationException",
                    "The execution role you provide must allow AWS EventBridge Scheduler to assume the role.", 400);
        }
    }

    private void requireEncryption(String operation, Schedule schedule, Caller caller) {
        if (schedule.getKmsKeyArn() != null) {
            keys.requireEncryption(operation, schedule, caller);
        }
    }

    private String buildGroupArn(String region, String name) {
        return regionResolver.buildArn("scheduler", region, GROUP_RESOURCE + name);
    }

    private static String groupKey(String region, String name) {
        return "group:" + region + ":" + name;
    }

    private String buildScheduleArn(String region, String groupName, String name) {
        return regionResolver.buildArn("scheduler", region, SchedulerResourceType.SCHEDULE.prefix() + groupName + "/" + name);
    }

    private static String scheduleKey(String region, String groupName, String name) {
        return "schedule:" + region + ":" + groupName + ":" + name;
    }
}
