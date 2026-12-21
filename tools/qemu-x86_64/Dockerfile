FROM debian:trixie-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0 AS build
RUN sed 's/^Types: deb$/Types: deb-src/' /etc/apt/sources.list.d/debian.sources > /etc/apt/sources.list.d/galiais-src.sources
RUN apt-get update -qq && apt-get install -y --no-install-recommends build-essential dpkg-dev pkg-config libglib2.0-dev libpixman-1-dev meson ninja-build python3-venv python3-setuptools python3-wheel flex bison libcapstone-dev libzstd-dev zlib1g-dev
WORKDIR /build
RUN apt-get source qemu=1:10.0.13+ds-0+deb13u1 && \
    echo 'a426c892e5369058c3423816c8625bc8010bb5a58ece57261f62b64ee4d765ad  qemu_10.0.13+ds-0+deb13u1.dsc' | sha256sum -c -
WORKDIR /build/qemu-10.0.13+ds/out
COPY proc-exe.patch /build/proc-exe.patch
RUN patch -d .. -p1 < /build/proc-exe.patch
RUN ../configure --target-list=x86_64-linux-user --disable-pie --static --disable-docs --disable-tools --disable-werror --disable-download --disable-install-blobs --extra-ldflags=-Wl,-z,max-page-size=65536 && \
    ninja -j4 qemu-x86_64 && strip qemu-x86_64
WORKDIR /sources
COPY Dockerfile proc-exe.patch ./
RUN cp /build/*.dsc /build/*.xz . && \
    apt-get source --download-only gcc-14=14.2.0-19 glibc=2.41-12+deb13u5 capstone=5.0.7-1~deb13u1 glib2.0=2.84.4-3~deb13u5 pcre2=10.46-1~deb13u3 sysprof=48.0-2 && \
    mkdir -p /out/notices && cp -L /build/qemu-*/debian/copyright /out/notices/QEMU && \
    for pkg in libc6-dev libglib2.0-dev libcapstone-dev libsysprof-capture-4-dev libpcre2-dev libatomic1; do cp -L "/usr/share/doc/$pkg/copyright" "/out/notices/$pkg"; done && \
    cp -Lr /usr/share/common-licenses /out/notices/ && \
    tar --sort=name --mtime=@0 --owner=0 --group=0 -czf /out/qemu-notices.tar.gz -C /out/notices . && \
    tar --sort=name --mtime=@0 --owner=0 --group=0 -cf /out/qemu-corresponding-source.tar -C /sources . && \
    cp /build/qemu-*/out/qemu-x86_64 /out/libbin_qemu_x86_64.so
FROM scratch
COPY --from=build /out/libbin_qemu_x86_64.so /out/qemu-notices.tar.gz /out/qemu-corresponding-source.tar /
