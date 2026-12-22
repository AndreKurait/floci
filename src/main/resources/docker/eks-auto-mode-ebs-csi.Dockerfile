# EKS Auto Mode block storage: the upstream aws-ebs-csi-driver, compiled with a plugin that registers it as
# ebs.csi.eks.amazonaws.com, on the driver's own runtime image, with the CSI sidecars it runs beside.
# Each base is pinned by its tag and the digest of that tag's index, so a build takes these images and no others.
FROM docker.io/library/golang:1.27.5@sha256:3e9fdd830830e9c6005d172aefd8a14aa1fd193c9975c6cb244b7810173f6d1a AS builder
WORKDIR /src
# Docker's classic builder, which Floci builds with, takes no ADD --checksum: the download is checked here instead.
RUN curl -fsSL -o /src.tar.gz \
        https://github.com/kubernetes-sigs/aws-ebs-csi-driver/archive/refs/tags/v1.70.0.tar.gz \
    && echo '1a389caca0b9c412da553e8cdc2ef18c322908fe37347a0f56369bd7dafd4f71  /src.tar.gz' | sha256sum -c - \
    && tar -xzf /src.tar.gz --strip-components=1 && rm /src.tar.gz
COPY eks-auto-mode-ebs-csi-plugin.go pkg/plugin/plugin.go
RUN PKG=github.com/kubernetes-sigs/aws-ebs-csi-driver; CGO_ENABLED=0 go build -mod=readonly \
    -ldflags "-X ${PKG}/pkg/driver.driverVersion=v1.70.0 -X ${PKG}/pkg/cloud.driverVersion=v1.70.0 -s -w" \
    -o /aws-ebs-csi-driver ./cmd/

FROM public.ecr.aws/csi-components/csi-provisioner:v6.4.1-eksbuild.1@sha256:232d8b847aa7739e597066f4d19c8266b56a082f0c0a6247a89ea912fdf69ec3 AS provisioner
FROM public.ecr.aws/csi-components/csi-attacher:v4.13.1-eksbuild.1@sha256:f0bd3b5fe1a84d095bcd7e7b7f0fde6b90dacc5093313f3468aad9017664bc60 AS attacher
FROM public.ecr.aws/csi-components/csi-resizer:v2.3.1-eksbuild.1@sha256:4ab439dc3f099e299c08705676766c8a93c67ae8178f92536e3e15a67f1d1288 AS resizer
FROM public.ecr.aws/csi-components/csi-node-driver-registrar:v2.18.1-eksbuild.1@sha256:a77fd0d8d7b57b5785ba38d694ad02793e3e3eaf6d1fdc96e9ebb2cc6b3540c4 AS registrar

FROM public.ecr.aws/ebs-csi-driver/aws-ebs-csi-driver:v1.70.0@sha256:fb946821ebe26fdcd7fb9a6adc4e38b2c636957c42bdd2cb06723e77f834fce9
COPY --from=builder /aws-ebs-csi-driver /bin/aws-ebs-csi-driver
COPY --from=provisioner /csi-provisioner /bin/csi-provisioner
COPY --from=attacher /csi-attacher /bin/csi-attacher
COPY --from=resizer /csi-resizer /bin/csi-resizer
COPY --from=registrar /csi-node-driver-registrar /bin/csi-node-driver-registrar
