package io.floci.aws.services.ec2;

import jakarta.enterprise.context.RequestScoped;

import java.util.HashMap;
import java.util.Map;

/**
 * Keeps the security group a request names by {@code GroupName} alone the same between IAM evaluation and the
 * operation in the same request: IAM's reading of the name ({@link Ec2Service#authorizationGroupIdByName}) is
 * recorded here, and the operation acts on that group or refuses the name as missing. A holder rather than the id
 * passed through: the Query handlers read only the form as sent, which IAM does not rewrite.
 */
@RequestScoped
public class Ec2SecurityGroupSelections {

    private record Key(String account, String region, String name) {
    }

    /** A null id records that the name named no group when IAM read it. */
    record Selection(String id) {
    }

    private final Map<Key, Selection> selections = new HashMap<>();

    /** Records {@code id} as the group {@code name} named; the first reading in the request stands. */
    Selection pin(String account, String region, String name, String id) {
        return selections.computeIfAbsent(new Key(account, region, name), ignored -> new Selection(id));
    }

    /** The reading {@link #pin} recorded, or null when IAM read none for the name. */
    Selection get(String account, String region, String name) {
        return selections.get(new Key(account, region, name));
    }
}
