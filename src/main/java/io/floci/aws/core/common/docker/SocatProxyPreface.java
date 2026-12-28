package io.floci.aws.core.common.docker;

import io.floci.aws.config.NetworkExposureGuard;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Hands each connection of a socat listener on to Floci behind a PROXY preface, which names the client and the address
 * it dialled.
 *
 * <p>The listener runs {@link #script} for a connection and gives it the client's own socket. The script connects to
 * Floci, writes the preface and becomes one socat that joins the two sockets, so either side's end reaches the other
 * at once. With {@code cat} and a second socat in a pipeline, Floci's end does not reach the client: one that reads to
 * the end waits for ever, and one that pools connections takes an idle connection Floci has closed for a live one.
 */
public final class SocatProxyPreface {

    /** How long one side may stay open and silent after the other ended: a Network Load Balancer's idle timeout. */
    private static final int HALF_OPEN_SECONDS = 350;
    /** The longest preface of version 1 of the PROXY protocol, its end included, as the HAProxy project gives it. */
    private static final int MAX_LENGTH = 107;
    /** How long a listener waits for a preface, which the script writes as soon as it is connected. */
    private static final int READ_TIMEOUT_MILLIS = 30_000;

    /** The listener's second socat address: runs the script at {@code path} on the client's socket. */
    public static String run(String path) {
        return "EXEC:'sh " + path + "',nofork";
    }

    /** The script for connections to {@code backend}, a socat address that connects to Floci. */
    public static String script(String backend) {
        return """
                set -eu
                if [ "${1:-}" = relay ]; then
                    printf '%%s\\r\\n' "$FLOCI_PROXY_PREFACE"
                    exec socat -t %d FD:3,shut-down FD:0,shut-down
                fi
                peer=$SOCAT_PEERADDR
                local=$SOCAT_SOCKADDR
                family=TCP4
                case "$local" in
                    *:*)
                        family=TCP6
                        peer=${peer#\\[}
                        peer=${peer%%\\]}
                        local=${local#\\[}
                        local=${local%%\\]}
                        ;;
                esac
                export FLOCI_PROXY_PREFACE="PROXY $family $peer $local $SOCAT_PEERPORT $SOCAT_SOCKPORT"
                exec socat %s "EXEC:'sh $0 relay',nofork" 3<&0
                """.formatted(HALF_OPEN_SECONDS, backend);
    }

    /**
     * The client that the preface on {@code connection} names; reads nothing after it, which is the client's own.
     * Anyone can write a preface, so only one of a relay known as such is to be read. Empty when the connection begins
     * with anything else.
     *
     * @throws IOException when the connection fails, or nothing comes in time
     */
    static Optional<InetAddress> readClient(Socket connection) throws IOException {
        int timeout = connection.getSoTimeout();
        connection.setSoTimeout(READ_TIMEOUT_MILLIS);
        String[] parts = line(connection.getInputStream()).split(" ", -1);
        connection.setSoTimeout(timeout);
        boolean preface = parts.length == 6 && "PROXY".equals(parts[0])
                && ("TCP4".equals(parts[1]) || "TCP6".equals(parts[1])) && NetworkExposureGuard.isIpLiteral(parts[2]);
        return preface ? Optional.of(InetAddress.getByName(parts[2])) : Optional.empty();
    }

    /** The first line, without its end; empty when it is longer than a preface, or the stream ends in it. */
    private static String line(InputStream in) throws IOException {
        byte[] line = new byte[MAX_LENGTH];
        for (int length = 0; length < MAX_LENGTH; length++) {
            int next = in.read();
            if (next < 0) {
                break;
            }
            line[length] = (byte) next;
            if (next == '\n') {
                return length > 0 && line[length - 1] == '\r'
                        ? new String(line, 0, length - 1, StandardCharsets.US_ASCII) : "";
            }
        }
        return "";
    }

    private SocatProxyPreface() {
    }
}
