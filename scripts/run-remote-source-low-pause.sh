#!/bin/sh
set -eu

if [ "$#" -lt 1 ] || [ ! -f "$1" ]; then
    printf 'Usage: %s SOURCE_JAR [SPRING_ARGUMENT ...]\n' "$0" >&2
    exit 2
fi

exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xms64m -Xmx256m -XX:+UseZGC -XX:+ZGenerational \
    -jar "$@" --shadow.mode=REMOTE --shadow.role=SOURCE
