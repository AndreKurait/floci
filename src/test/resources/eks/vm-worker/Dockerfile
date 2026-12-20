# Private EKS worker VM image for Floci's guestRuntime: image contract. Never a stock catalog image; built offline
# (--pull=false) from hashed, archived inputs only:
#   EMULATOR_IMAGE = sha256:6f9424d046105643d323d371db89e84fdd378ada60b2f96a1ca1eb0bbbc6d033 (QEMU 11.0.0, passt,
#                    guest kernel 6.12.113-138.209.amzn2023.x86_64)
#   rootfs.qcow2   = guest-rootfs.qcow2 from package-rootfs.py: the disk of the rootfs.Dockerfile image (the verified
#                    worker VM rootfs plus sshd, EC2 Instance Connect, the guest CNI file, the guest metadata hop and the
#                    trust-anchor unit), hash recorded in its guest-rootfs-proof.json
#   initrd.img     = sha256:d2b37d0f4b399edfc4e633117bde5385459891bbef99f9c3c84cf77474b7f7c7
ARG EMULATOR_IMAGE
FROM ${EMULATOR_IMAGE}
COPY --chown=65534:65534 --chmod=0444 rootfs.qcow2 /opt/floci-vm/rootfs.qcow2
COPY --chown=65534:65534 --chmod=0444 initrd.img /opt/floci-vm/initrd.img
COPY --chmod=0555 launcher.py /usr/local/lib/floci-vm/launcher.py
COPY --chmod=0555 floci-guest-exec /usr/local/bin/floci-guest-exec
COPY --chmod=0555 floci-vm-control /usr/local/bin/floci-vm-control
COPY --chown=65534:65534 --chmod=0700 state/ /var/lib/floci-vm/
LABEL io.floci.ec2.guest-agent="qemu-ga" io.floci.ec2.guest-vm="true" io.floci.ec2.guest-volumes="nbd"
USER 65534:65534
STOPSIGNAL SIGTERM
ENTRYPOINT ["/usr/bin/python3", "-I", "/usr/local/lib/floci-vm/launcher.py"]
CMD []
