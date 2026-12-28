package io.floci.aws.core.common.dns;

import io.floci.core.dns.DnsPackets;
import io.floci.core.dns.DnsRecord;

public record PtrRecord(String target) implements DnsRecord {
    @Override
    public int type() {
        return 12;
    }

    @Override
    public byte[] data() {
        return DnsPackets.encodeName(target);
    }
}
