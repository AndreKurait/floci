FROM docker.io/library/alpine:3.21 AS init-build
RUN apk add --no-cache build-base
COPY ec2-init.c ec2-usage.c /src/
RUN for program in ec2-init ec2-usage; do \
        cc -Os -static -Wall -Wextra -Werror -o /floci-$program /src/$program.c || exit 1; done

FROM docker.io/library/alpine:3.21
# The last four are those of ec2-volume-helper.Dockerfile: the published images use this helper for EC2's volumes, too.
RUN apk add --no-cache nftables iproute2 socat curl iptables dante-server zstd blkid e2fsprogs losetup
COPY --from=init-build /floci-ec2-init /floci-ec2-usage /usr/local/bin/
CMD ["sleep", "2147483647"]
