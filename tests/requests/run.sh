#!/bin/sh
# Tests how hemera treats failing requests, overlapping loads and dying engines, against a real
# hemera built from src/ with a fake engine and provider. Needs a JDK (21+) and python3.
set -e
cd "$(dirname "$0")/../.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
javac --release 21 -d "$work/bin" $(find src -name '*.java')
python3 tests/requests/requests_test.py "$work/bin"
