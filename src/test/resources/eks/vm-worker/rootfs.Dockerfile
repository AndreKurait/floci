# The guest VM's root filesystem: the verified worker VM rootfs image plus sshd, EC2 Instance Connect and Floci's guest
# files, nothing else. Built offline (--pull=false --network=none) from hashed inputs only; its export becomes the disk
# through package-rootfs.py (mke2fs -d, device nodes written only into the disk's inode table, never mounted).
#   ROOTFS_IMAGE       = sha256:e15123d991c1daf3975975bb2c94ed38b3d04f7d18a075e51a3b219bd25ce8f5 (worker VM rootfs:
#                        AL2023 EKS worker, guest kernel 6.12.113-138.209.amzn2023.x86_64, systemd-networkd, QGA)
#   rpms/              = openssh-server, openssh-clients, ec2-instance-connect, awscli-2 and their `dnf download
#                        --resolve` closure at releasever 2023.12.20261102, each signed by key d832c631 (rpms.sha256).
#                        awscli-2 is the `aws` nodeadm's kubeconfig runs as its credential plugin (`aws eks get-token`),
#                        as the EKS optimized AMI has it; without it every kubelet API call fails (q5-kvm-07).
#   RPM-GPG-KEY-amazon-linux-2023 = sha256:664b632018bd84f9b249be7bd26937c560edb2f2bfc0cbc01ec5a7b4e06aad56
#   COREDNS_IMAGE      = registry.k8s.io/coredns/coredns@sha256:<digest recorded with the closure audit>: the official
#                        CoreDNS release image, from which only its /coredns binary is taken. It is the node's own
#                        cluster DNS (coredns.service), as EKS Auto Mode nodes run CoreDNS as a systemd service rather
#                        than as a Deployment; Auto Mode ships CoreDNS 1.11 through 1.14.
#   guest/*, 10-floci-guest-bridge.conflist, kubelet_sysctl_check.py = this directory
ARG ROOTFS_IMAGE
ARG COREDNS_IMAGE
FROM ${COREDNS_IMAGE} AS coredns
FROM ${ROOTFS_IMAGE}
ARG COREDNS_IMAGE
# Only a digest-pinned official CoreDNS release image.
RUN case "$COREDNS_IMAGE" in registry.k8s.io/coredns/coredns@sha256:*) ;; *) exit 1 ;; esac \
 && printf '%s' "${COREDNS_IMAGE#registry.k8s.io/coredns/coredns@sha256:}" | grep -Eqx '[0-9a-f]{64}'
# The base image must not already configure what this recipe adds.
RUN test -z "$(ls /etc/cni/net.d 2>/dev/null)" \
 && ! rpm -q openssh-server && ! rpm -q ec2-instance-connect && ! rpm -q awscli-2 \
 && ! ls /etc/ssh/ssh_host_*key 2>/dev/null \
 && ! id coredns 2>/dev/null && ! test -e /usr/local/bin/coredns && ! test -e /etc/coredns \
 && ! test -e /usr/share/floci-guest
COPY RPM-GPG-KEY-amazon-linux-2023 /tmp/guest-key
COPY rpms/ /tmp/guest-rpms/
RUN rpm --import /tmp/guest-key \
 && dnf --disablerepo='*' --setopt=localpkg_gpgcheck=1 --setopt=install_weak_deps=False -y install /tmp/guest-rpms/*.rpm \
 && rm -rf /tmp/guest-rpms /tmp/guest-key /var/cache/dnf
COPY --chmod=0644 10-floci-guest-bridge.conflist /etc/cni/net.d/10-floci-guest-bridge.conflist
COPY --chmod=0755 guest/floci-imds-hop /usr/local/libexec/floci-imds-hop
COPY --chmod=0755 guest/floci-eic-trust-anchor /usr/local/libexec/floci-eic-trust-anchor
COPY --chmod=0755 guest/floci-pause-digest /usr/local/libexec/floci-pause-digest
COPY --chmod=0755 guest/floci-coredns-config /usr/local/libexec/floci-coredns-config
COPY --from=coredns --chown=0:0 --chmod=0755 /coredns /usr/local/bin/coredns
# A container's export carries Docker's empty /etc/hosts placeholder over the image's own, so the guest had no localhost
# and CoreDNS's localhost listeners failed over DNS (q5-kvm-18); and the base image's own file is not AL2023's either
# (125 bytes, sha256 73e04a80..., against the setup package's 158). This is AL2023's stock /etc/hosts as
# setup-2.13.7-3.amzn2023.0.2 ships it, proven below by that package's own digest, for package-rootfs.py to put in place.
COPY --chmod=0644 guest/etc-hosts /usr/share/floci-guest/etc-hosts
COPY --chmod=0644 guest/floci-imds-hop.service guest/floci-imds-policy.service guest/floci-eic-trust-anchor.service \
     guest/floci-coredns-config.service guest/coredns.service /etc/systemd/system/
COPY --chmod=0644 guest/kubelet-floci-imds-policy.conf /etc/systemd/system/kubelet.service.d/50-floci-imds-policy.conf
COPY --chmod=0644 guest/kubelet-floci-pause-digest.conf /etc/systemd/system/kubelet.service.d/60-floci-pause-digest.conf
COPY --chmod=0644 guest/networkd-floci-imds.conf /etc/systemd/networkd.conf.d/50-floci-imds.conf
COPY --chmod=0644 guest/90-kubelet.conf /etc/sysctl.d/90-kubelet.conf
# A build-time check only (not in the guest's files): what systemd-sysctl applies at boot, after every sysctl.d file
# in its order, must be the kubelet's own tunables from guest/90-kubelet.conf.
COPY kubelet_sysctl_check.py /tmp/kubelet_sysctl_check.py
# The recipe's hosts file is the one the image's installed setup package records (its SHA-256 file digest), maps
# localhost to 127.0.0.1 and ::1, and the guest's hosts lookups read files before DNS. Each check prints what it
# compares and names itself when it fails (q3h-g4a-image-06 failed here without a word). No getent: in a build step
# /etc/hosts is BuildKit's own, not this file.
RUN hosts=/usr/share/floci-guest/etc-hosts \
 && fail() { echo "floci-hosts-check: FAILED: $1" >&2; exit 1; } \
 && algorithm="$(rpm -q --qf '%{FILEDIGESTALGO}' setup)" \
 && expected="$(rpm -q --qf '[%{FILEDIGESTS} %{FILENAMES}\n]' setup | awk '$2 == "/etc/hosts" {print $1}')" \
 && actual="$(sha256sum "$hosts" | cut -d' ' -f1)" \
 && echo "floci-hosts-check: $(rpm -q setup), file digest algorithm $algorithm (8 is SHA-256)" \
 && echo "floci-hosts-check: setup's /etc/hosts ${expected:-(none)}, the recipe's $actual ($(stat -c %s "$hosts") bytes)" \
 && { test "$algorithm" = 8 || fail "the setup package's file digests are not SHA-256 (algorithm $algorithm)"; } \
 && { test -n "$expected" || fail "the setup package records no digest for /etc/hosts"; } \
 && { test "$actual" = "$expected" || fail "the recipe's /etc/hosts is not the setup package's"; } \
 && echo "floci-hosts-check: localhost lines: $(grep -E '(^|[[:space:]])localhost([[:space:]]|$)' "$hosts" | tr '\n' '|')" \
 && { grep -Eq '^127\.0\.0\.1[[:space:]](.*[[:space:]])?localhost([[:space:]]|$)' "$hosts" \
      || fail "the recipe's /etc/hosts does not name localhost on 127.0.0.1"; } \
 && { grep -Eq '^::1[[:space:]](.*[[:space:]])?localhost([[:space:]]|$)' "$hosts" \
      || fail "the recipe's /etc/hosts does not name localhost on ::1"; } \
 && echo "floci-hosts-check: nsswitch $(grep -E '^hosts:' /etc/nsswitch.conf | tr '\n' '|')" \
 && { awk '$1 == "hosts:" { n++; for (i = 2; i <= NF; i++) { if ($i == "files") f = i; if ($i == "dns") d = i } } END { exit !(n == 1 && f && (!d || f < d)) }' /etc/nsswitch.conf \
      || fail "nsswitch.conf does not have one hosts line reading files before dns"; }
# Host keys are generated in each guest at first boot (sshd-keygen, cloud-init), never baked into the image, and
# cloud-init prints their fingerprints to the serial console as on EC2.
RUN useradd --system --no-create-home --home-dir / --shell /sbin/nologin coredns \
 && /usr/local/bin/coredns -version && /usr/local/bin/coredns -plugins | grep -Eqx ' *(dns\.)?kubernetes' \
 && systemctl enable sshd floci-imds-policy floci-imds-hop floci-eic-trust-anchor floci-coredns-config coredns \
 && ! ls /etc/ssh/ssh_host_*key 2>/dev/null \
 && grep -rqsE 'AuthorizedKeysCommand[ ="]+/opt/aws/bin/eic_run_authorized_keys' /etc/ssh /usr/lib/systemd/system/sshd.service.d \
 && test -x /opt/aws/bin/eic_curl_authorized_keys \
 && command -v update-ca-trust ssh scp nft aws ctr ip \
 && rpm -q awscli-2 && aws --version \
 && /usr/lib/systemd/systemd-sysctl --cat-config | /usr/bin/python3 -I /tmp/kubelet_sysctl_check.py \
 && rm /tmp/kubelet_sysctl_check.py \
 && /usr/bin/python3 -I -c 'import tarfile' \
 && rpm -qa --qf '%{NAME} %{EPOCHNUM}:%{VERSION}-%{RELEASE}.%{ARCH}\n' | sort > /etc/eks/floci-guest-rpm-pins.txt
