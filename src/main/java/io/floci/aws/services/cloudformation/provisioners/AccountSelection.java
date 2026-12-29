package io.floci.aws.services.cloudformation.provisioners;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The accounts that an {@code AccountFilterType} takes of an organizational unit: the {@code accounts}, or all the
 * unit has but these. What two groups of a template take of one unit adds up, and an update deletes what the template
 * took before and no longer takes.
 *
 * @see <a href="https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-cloudformation/blob/7245f76daea80cbd14a8ebdb9abaa4a3751c0245/aws-cloudformation-stackset/src/main/java/software/amazon/cloudformation/stackset/util/AltStackInstancesCalculator.java">AltStackInstancesCalculator</a>
 */
@RegisterForReflection
record AccountSelection(boolean allBut, Set<String> accounts) {

    static final AccountSelection ALL = new AccountSelection(true, Set.of());
    static final AccountSelection NOTHING = new AccountSelection(false, Set.of());

    static AccountSelection of(String filter, Iterable<String> accounts) {
        Set<String> named = new LinkedHashSet<>();
        accounts.forEach(named::add);
        return switch (filter == null ? "NONE" : filter) {
            case "INTERSECTION" -> new AccountSelection(false, named);
            case "DIFFERENCE" -> new AccountSelection(true, named);
            default -> ALL;
        };
    }

    /** The {@code AccountFilterType} that takes these accounts, or null for the whole unit. */
    String filter() {
        return !allBut ? "INTERSECTION" : accounts.isEmpty() ? null : "DIFFERENCE";
    }

    boolean takesNone() {
        return equals(NOTHING);
    }

    AccountSelection and(AccountSelection other) {
        if (allBut && !other.allBut) {
            return other.and(this);
        }
        Set<String> both = new LinkedHashSet<>(accounts);
        if (allBut) {
            both.addAll(other.accounts);
        } else if (other.allBut) {
            both.removeAll(other.accounts);
        } else {
            both.retainAll(other.accounts);
        }
        return new AccountSelection(allBut, both);
    }

    AccountSelection or(AccountSelection other) {
        return complement().and(other.complement()).complement();
    }

    AccountSelection without(AccountSelection other) {
        return and(other.complement());
    }

    private AccountSelection complement() {
        return new AccountSelection(!allBut, accounts);
    }
}
