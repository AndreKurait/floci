package io.floci.aws.services.route53;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When the records and delegations of a hosted zone last answered a DNS query, for the Change Guardrails that keep what
 * is in use. It is not stored: "If Route 53 has no recorded activity for the record, [...] it allows the deletion".
 */
final class Route53QueryActivity {

    private static final Duration AFTER_LAST_ANSWER = Duration.ofMinutes(15);
    private static final Duration LONGEST = Duration.ofHours(1);

    private final Map<String, Instant> records = new ConcurrentHashMap<>();
    private final Map<String, Instant> zones = new ConcurrentHashMap<>();
    private final Clock clock;

    Route53QueryActivity(Clock clock) {
        this.clock = clock;
    }

    void asked(String zoneId) {
        zones.put(zoneId, clock.instant());
    }

    void answered(String zoneId, String recordName, String recordType) {
        records.put(key(zoneId, recordName, recordType), clock.instant());
    }

    /** "in use for 15 minutes plus its TTL after it last answered a query, up to a maximum of one hour" */
    boolean isRecordInUse(String zoneId, String recordName, String recordType, Long ttl) {
        return isInUse(records.get(key(zoneId, recordName, recordType)), ttl);
    }

    boolean isZoneInUse(String zoneId, Long ttl) {
        return isInUse(zones.get(zoneId), ttl);
    }

    void forget(String zoneId) {
        zones.remove(zoneId);
        records.keySet().removeIf(key -> key.startsWith(zoneId + " "));
    }

    void clear() {
        zones.clear();
        records.clear();
    }

    private boolean isInUse(Instant last, Long ttl) {
        if (last == null) {
            return false;
        }
        long seconds = ttl == null ? 0 : Math.clamp(ttl, 0, LONGEST.toSeconds());
        Duration kept = AFTER_LAST_ANSWER.plusSeconds(seconds);
        return clock.instant().isBefore(last.plus(kept.compareTo(LONGEST) > 0 ? LONGEST : kept));
    }

    private static String key(String zoneId, String recordName, String recordType) {
        return zoneId + " " + Route53Service.normalizeRecordName(recordName) + " " + recordType;
    }
}
