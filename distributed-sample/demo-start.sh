#!/bin/sh
set -eu
export SHADOW_TARGET_APIKEY
SHADOW_TARGET_APIKEY=$(cat /demo-tls/key)
if [ "$SHADOW_ROLE" = TARGET ]; then
    exec java -Xms32m -Xmx192m -XX:ActiveProcessorCount=2 \
        -Djavax.net.ssl.keyStore=/demo-tls/server.p12 -Djavax.net.ssl.keyStorePassword=changeit -jar /demo.jar
fi
exec java -Xms32m -Xmx192m -XX:ActiveProcessorCount=2 \
    -Djavax.net.ssl.trustStore=/demo-tls/trust.p12 -Djavax.net.ssl.trustStorePassword=changeit -jar /demo.jar
