# Managed TLS certificates

Floci's managed TLS listener uses an SNI certificate bundle. When AWS endpoint
spoofing is enabled, its regional and partition endpoint names are spread over
several certificates so a certificate message fits normal TLS client limits.
Each certificate retains the existing local names and IP addresses, allowing
local clients without DNS SNI to connect.

The bundle preserves the complete set of configured and learned names. It does
not broaden wildcard matching or disable hostname verification. Adding a local
custom domain renews the bundle with the existing key and CA, then reloads the
listener. Reset removes learned names while retaining configured names.

The TLS directory contains:

- `floci-root-ca.crt`: the CA clients trust.
- `floci-server.crt`: the complete configured and learned SAN inventory.
- `floci-server.key`: the existing managed private key.
- `floci-server.p12`: the listener's certificate bundle, written atomically with
  owner-only POSIX permissions because it contains the private key.
- `floci-server.metadata.json`: configured and learned name metadata.

Clients and workload containers continue trusting the CA. They do not need the
private key store. The complete inventory certificate can exceed a client's
handshake limit when spoofing is enabled; the managed listener serves the
appropriate certificate from the bundle instead.

Explicit certificates supplied through `floci.tls.cert-path` and
`floci.tls.key-path` continue using their supplied PEM files. Both those paths and
the generated bundle path are scalar configuration values, preserving Windows
backslashes and commas.
