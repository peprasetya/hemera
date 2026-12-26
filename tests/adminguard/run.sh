#!/bin/sh
# Admin-API cross-site guard checks, against a real hemera built from src/. Needs a JDK (21+).
set -e
cd "$(dirname "$0")/../.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
javac --release 21 -d "$work/bin" $(find src -name '*.java') tests/adminguard/AdminGuardTest.java
java -cp "$work/bin" AdminGuardTest "$work/home" "$work/bin"
