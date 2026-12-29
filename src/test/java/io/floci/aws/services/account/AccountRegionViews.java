package io.floci.aws.services.account;

import io.floci.aws.testing.MutableClock;
import software.amazon.awssdk.services.account.AccountClient;
import software.amazon.awssdk.services.account.model.Region;

import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

/** The Regions of an account as Account Management gives them. */
final class AccountRegionViews {

    /** A Region an account has disabled until it enables it. */
    static final String TARGET = "ap-southeast-7";

    private AccountRegionViews() {
    }

    /** The status of every Region by its name. */
    static Map<String, String> of(AccountClient account) {
        return account.listRegions(request -> request.maxResults(50)).regions().stream()
                .collect(Collectors.toMap(Region::regionName, Region::regionOptStatusAsString));
    }

    static String status(AccountClient account, String region) {
        return account.getRegionOptStatus(request -> request.regionName(region)).regionOptStatusAsString();
    }

    /** The status of the {@link #TARGET} once a change of it is complete. */
    static String settled(AccountClient account, MutableClock clock) {
        for (int read = 0; read < 100; read++) {
            String status = status(account, TARGET);
            if (!status.endsWith("ING")) {
                return status;
            }
            clock.advance(Duration.ofMillis(25));
        }
        throw new AssertionError("The change of " + TARGET + " did not complete");
    }
}
