FROM docker.io/library/alpine:3.21@sha256:bc21487101ae47172509130ee1092cc273a831968d64b617776d1f69c81e42ab
# zstd compresses snapshots; the others prepare and check the file systems of image-owned mounts, which BusyBox's cannot.
RUN apk add --no-cache zstd blkid e2fsprogs losetup
CMD ["sleep", "2147483647"]
