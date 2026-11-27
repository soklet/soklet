#!/bin/sh

set -eu

script_directory=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
pom=${1:-"$script_directory/../pom.xml"}
exec node "$script_directory/soklet-artifact.mjs" "$pom"
