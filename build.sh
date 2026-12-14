#!/bin/bash
set -euo pipefail

plugin_dir=$(cd "$(dirname "$0")" && pwd)
ide_dir=${1:-/Applications/PyCharm.app}
if [[ -d "$ide_dir/Contents/lib" ]]; then
    ide_dir="$ide_dir/Contents"
    bundled_javac="$ide_dir/jbr/Contents/Home/bin/javac"
else
    bundled_javac="$ide_dir/jbr/bin/javac"
fi
javac=${JAVAC:-$bundled_javac}
if [[ ! -d "$ide_dir/lib" || ! -x "$javac" ]]; then
    printf 'Provide the PyCharm installation path and, if needed, set JAVAC to a JDK 25 compiler.\n' >&2
    exit 1
fi
build_dir=$(mktemp -d)
trap 'rm -rf "$build_dir"' EXIT

mkdir -p "$build_dir/classes" "$build_dir/RepositoryPicker/lib" "$plugin_dir/build"
"$javac" --release 25 -proc:none -classpath "$ide_dir/lib/*" \
    -d "$build_dir/classes" "$plugin_dir/src/local/repopicker/"*.java
cp -R "$plugin_dir/src/META-INF" "$build_dir/classes/"
(
    cd "$build_dir/classes"
    /usr/bin/zip -qr "$build_dir/RepositoryPicker/lib/repository-picker.jar" .
)
(
    cd "$build_dir"
    /usr/bin/zip -qr repository-picker.zip RepositoryPicker
)
mv "$build_dir/repository-picker.zip" "$plugin_dir/build/repository-picker.zip"
printf 'Built %s\n' "$plugin_dir/build/repository-picker.zip"
