package io.floci.aws.core.common.docker;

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

    private SocatProxyPreface() {
    }
}
