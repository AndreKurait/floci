package io.floci.aws.services.msk.iam;

import io.floci.aws.config.ServerCertificateRenewal;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ListenBacklog;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Permissions;
import org.jboss.logging.Logger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

/** One cluster's listener for IAM clients: TLS under its brokers' names, and then {@link MskIamConnection}. */
final class MskIamListener implements MskIamConnection.Cluster {

    private static final Logger LOG = Logger.getLogger(MskIamListener.class);
    /** "Maximum TCP connections per broker (IAM Access control)" of the MSK quotas. */
    private static final int MAX_CONNECTIONS = 3000;
    /** How long a client may take to sign in, from the moment it connects. */
    private static final Duration SIGN_IN = Duration.ofSeconds(10);
    /** Kafka's default {@code connections.max.idle.ms}. */
    private static final Duration IDLE = Duration.ofMinutes(10);
    private static final int CONNECT_MILLIS = 5000;
    /** Between attempts to accept once one failed, as it does for as long as there is no file descriptor free. */
    private static final Duration ACCEPT_PAUSE = Duration.ofMillis(200);

    private final AwsArnUtils.Arn arn;
    private final MskIamListeners.Cluster cluster;
    private final MskIamListeners.Place place;
    private final MskIamAccess access;
    private final ServerCertificateRenewal certificates;
    private final Duration signInTime;
    private final Set<String> brokerNames;
    private final ServerSocket socket;
    private final Semaphore free = new Semaphore(MAX_CONNECTIONS);
    /** The clients' connections and those to the broker, to close with the listener. */
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    private volatile ServerCertificateRenewal.Leaf leaf;
    private volatile Map<Integer, int[]> brokerVersions;

    MskIamListener(AwsArnUtils.Arn arn, MskIamListeners.Cluster cluster, MskIamListeners.Place place,
                   MskIamAccess access, ServerCertificateRenewal certificates)
            throws IOException, GeneralSecurityException {
        this(arn, cluster, place, access, certificates, SIGN_IN);
    }

    MskIamListener(AwsArnUtils.Arn arn, MskIamListeners.Cluster cluster, MskIamListeners.Place place,
                   MskIamAccess access, ServerCertificateRenewal certificates, Duration signInTime)
            throws IOException, GeneralSecurityException {
        this.arn = arn;
        this.cluster = cluster;
        this.place = place;
        this.access = access;
        this.certificates = certificates;
        this.signInTime = signInTime;
        this.brokerNames = cluster.brokerNames().stream().map(name -> name.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        this.leaf = certificates.issue(cluster.brokerNames());
        this.socket = ListenBacklog.acceptSocket(0, ListenBacklog.ACCEPT, InetAddress.getByName(place.bind()));
        Thread.ofVirtual().name("msk-iam-accept-" + arn.resource()).start(this::accept);
    }

    int port() {
        return socket.getLocalPort();
    }

    private void accept() {
        while (!closed) {
            try {
                Socket client = socket.accept();
                if (!place.admits(client.getInetAddress()) || !free.tryAcquire()) {
                    LOG.debugv("A connection to {0} from {1} is not taken", arn, client.getInetAddress());
                    close(client);
                    continue;
                }
                Thread.ofVirtual().name("msk-iam-" + arn.resource()).start(() -> {
                    try {
                        serve(client);
                    } finally {
                        free.release();
                    }
                });
            } catch (IOException e) {
                if (!closed) {
                    LOG.warnv("Accept error of the IAM listener of {0}: {1}", arn, e.getMessage());
                    LockSupport.parkNanos(ACCEPT_PAUSE.toNanos());
                }
            }
        }
    }

    private void serve(Socket client) {
        AtomicBoolean signedIn = new AtomicBoolean();
        // A read's own timeout starts again with every byte, so the time to sign in is kept beside it.
        Thread deadline = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(signInTime);
            } catch (InterruptedException e) {
                return;
            }
            if (!signedIn.get()) {
                close(client);
            }
        });
        open.add(client);
        try {
            if (closed) {
                return;
            }
            client.setTcpNoDelay(true);
            client.setSoTimeout((int) IDLE.toMillis());
            SSLSocket encrypted = (SSLSocket) tls().getSocketFactory().createSocket(client,
                    client.getInetAddress().getHostAddress(), client.getPort(), true);
            encrypted.setUseClientMode(false);
            encrypted.startHandshake();
            new MskIamConnection(encrypted, this, () -> signedIn.set(true)).serve();
            encrypted.close();
        } catch (IOException | GeneralSecurityException e) {
            LOG.debugv("A connection to {0} ended: {1}", arn, e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnv(e, "A connection to {0} failed", arn);
        } finally {
            deadline.interrupt();
            open.remove(client);
            close(client);
        }
    }

    private SSLContext tls() throws IOException, GeneralSecurityException {
        if (certificates.due(leaf)) {
            synchronized (this) {
                if (certificates.due(leaf)) {
                    leaf = certificates.issue(cluster.brokerNames());
                }
            }
        }
        return leaf.context();
    }

    /** Stops listening and ends the open connections, those to the broker with them. */
    void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException e) {
            LOG.warnv(e, "The IAM listener of {0} did not close", arn);
        }
        open.forEach(MskIamListener::close);
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            LOG.debugv("A connection did not close: {0}", e.getMessage());
        }
    }

    @Override
    public AwsArnUtils.Arn arn() {
        return arn;
    }

    @Override
    public String advertisedHost() {
        return cluster.brokerNames().getFirst();
    }

    @Override
    public int advertisedPort() {
        return MskIamListeners.PORT;
    }

    @Override
    public Optional<Permissions> signIn(String mechanism, ByteBuffer message) {
        return access.signIn(mechanism, message, arn, brokerNames);
    }

    /** Asked of the broker once: a broker that is started again gets a new listener. */
    @Override
    public Map<Integer, int[]> brokerVersions() throws IOException {
        Map<Integer, int[]> known = brokerVersions;
        if (known == null) {
            try (Socket broker = connectToBroker()) {
                broker.setSoTimeout(CONNECT_MILLIS);
                known = MskIamConnection.askVersions(broker);
            }
            brokerVersions = known;
        }
        return known;
    }

    @Override
    public Socket connectToBroker() throws IOException {
        Socket broker = new Socket();
        try {
            broker.connect(new InetSocketAddress(cluster.broker().host(), cluster.broker().port()), CONNECT_MILLIS);
            broker.setTcpNoDelay(true);
            broker.setSoTimeout((int) IDLE.toMillis());
            open.removeIf(Socket::isClosed);
            open.add(broker);
            if (closed) {
                throw new IOException("The listener is closed");
            }
            return broker;
        } catch (IOException e) {
            close(broker);
            throw e;
        }
    }
}
