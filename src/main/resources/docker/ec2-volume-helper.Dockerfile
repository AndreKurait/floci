FROM docker.io/library/alpine:3.21
# zstd compresses snapshots; the others prepare and check the file systems of image-owned mounts, which BusyBox's cannot.
RUN apk add --no-cache zstd blkid e2fsprogs losetup
CMD ["sleep", "2147483647"]
