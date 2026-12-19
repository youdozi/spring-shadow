#!/bin/sh
set -eu
umask 077
if [ -s /target/server.p12 ] && [ -s /target/key ] && [ -s /source/trust.p12 ] && [ -s /source/key ]; then
    exit 0
fi
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
keytool -genkeypair -alias target -keyalg RSA -keysize 2048 -validity 30 \
    -dname CN=target -ext SAN=dns:target -storetype PKCS12 \
    -keystore "$work/server.p12" -storepass changeit
keytool -exportcert -alias target -keystore "$work/server.p12" -storepass changeit -file "$work/target.cer"
keytool -importcert -noprompt -alias target -file "$work/target.cer" -storetype PKCS12 \
    -keystore "$work/trust.p12" -storepass changeit
od -An -v -N32 -tx1 /dev/urandom | tr -d ' \n' > "$work/key"
test "$(wc -c < "$work/key" | tr -d ' ')" = 64
cp "$work/server.p12" "$work/key" /target/
cp "$work/trust.p12" "$work/key" /source/
