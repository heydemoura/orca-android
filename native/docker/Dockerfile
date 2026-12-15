FROM debian:trixie
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends build-essential cmake ninja-build git python3 m4 autoconf automake libtool pkg-config curl wget unzip xz-utils bzip2 file texinfo ca-certificates patch gettext && rm -rf /var/lib/apt/lists/*
