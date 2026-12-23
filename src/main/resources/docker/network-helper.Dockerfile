FROM docker.io/library/alpine:3.21 AS init-build
RUN apk add --no-cache build-base
COPY ec2-init.c /src/ec2-init.c
RUN cc -Os -static -Wall -Wextra -Werror -o /floci-ec2-init /src/ec2-init.c

FROM docker.io/library/alpine:3.21
# The last four are those of ec2-volume-helper.Dockerfile: the published images use this helper for EC2's volumes, too.
RUN apk add --no-cache nftables iproute2 socat curl iptables dante-server zstd blkid e2fsprogs losetup
COPY --from=init-build /floci-ec2-init /usr/local/bin/floci-ec2-init
CMD ["sleep", "2147483647"]
