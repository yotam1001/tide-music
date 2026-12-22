#!/bin/bash
# One-time setup, run as root in a dedicated Ubuntu 22.04 WSL distribution.
# 22.04 is the oldest supported system, so packages built here run on glibc 2.35+.
set -euo pipefail
id ci >/dev/null 2>&1 || useradd -m -s /bin/bash ci
echo 'ci ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/ci
chmod 440 /etc/sudoers.d/ci
# No Windows drives or programs inside the CI environment.
cat > /etc/wsl.conf <<'CONF'
[boot]
systemd=true
[automount]
enabled=false
[interop]
enabled=false
appendWindowsPath=false
[user]
default=ci
CONF
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq build-essential curl git jq python3 python3-venv python3-pip \
  docker.io unzip zip xz-utils file openssl ca-certificates dbus-x11 >/dev/null
usermod -aG docker ci
