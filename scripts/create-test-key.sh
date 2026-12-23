#!/bin/sh
# Local install/update identity for field trials. Keep this directory private and backed up.
set -eu
cd "$(dirname "$0")/.."
umask 077
if [ -e .signing/field.p12 ] || [ -e .signing/password ]; then
    echo 'Existing signing material found. Refusing to replace it.' >&2
    exit 1
fi
mkdir -p .signing
openssl rand -hex 32 > .signing/password
keytool -genkeypair -keystore .signing/field.p12 -storetype PKCS12 \
    -storepass:file .signing/password -alias carbridge -keyalg RSA -keysize 3072 \
    -validity 10950 -dname "CN=CarBridge G9 Field Test"
