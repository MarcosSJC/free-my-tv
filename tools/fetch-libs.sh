#!/usr/bin/env bash
# Fetches the libraries the Live TV tab plays with (Media3/ExoPlayer and what it needs) into libs/, each checked against
# the SHA-256 pinned below. From Google's Maven repository and Maven Central only. build.sh runs it when libs/ is empty.
set -euo pipefail
cd "$(dirname "$0")/.."
G=https://dl.google.com/android/maven2
C=https://repo1.maven.org/maven2
M3=1.4.1
# name | url | sha256 (empty: print it, for pinning)
LIBS="
media3-common|$G/androidx/media3/media3-common/$M3/media3-common-$M3.aar|973e5e7b0ecf8e6c8cd825cab35145b84c56020af7c3ec52815e595ef71baa16
media3-container|$G/androidx/media3/media3-container/$M3/media3-container-$M3.aar|65b6d22c96dfb5ce76754b08f5b004ee0dbdbe60793c5eab9f95c1f54f95f4b0
media3-database|$G/androidx/media3/media3-database/$M3/media3-database-$M3.aar|2170ae6448cd499fc570dafa81e5687ad813995b7c2b7ff6801acaaa9a88bb4a
media3-datasource|$G/androidx/media3/media3-datasource/$M3/media3-datasource-$M3.aar|1c0bb41ee88a6bfaf24720bbfe2d29a033abad21c30e0921efbdce6c1fa28842
media3-decoder|$G/androidx/media3/media3-decoder/$M3/media3-decoder-$M3.aar|f7d97c5a39dca3c3c21bc8a70145d931d8633ed0dae89198c370e7b7e3c3f183
media3-extractor|$G/androidx/media3/media3-extractor/$M3/media3-extractor-$M3.aar|1f51e4633e1e6137f0a4b80552afc399e269208b700352f96543d4513be6bf28
media3-exoplayer|$G/androidx/media3/media3-exoplayer/$M3/media3-exoplayer-$M3.aar|66cd0f99209191660823d32c8fc329e383a8a7ff33e0d676632387361abcba70
media3-exoplayer-hls|$G/androidx/media3/media3-exoplayer-hls/$M3/media3-exoplayer-hls-$M3.aar|43546b6b2ef0c2816f5d3af181c2179a5c1bddb9df85b7b84b3428cd37c887de
annotation|$G/androidx/annotation/annotation/1.3.0/annotation-1.3.0.jar|97dc45afefe3a1e421da42b8b6e9f90491477c45fc6178203e3a5e8a05ee8553
annotation-experimental|$G/androidx/annotation/annotation-experimental/1.3.1/annotation-experimental-1.3.1.aar|e4d49dc3880b7b7437ea54ce71461e02897faa4e1ecc53e63ecadb1a14c20c9c
collection|$G/androidx/collection/collection/1.2.0/collection-1.2.0.jar|16d77e8c443fa55fe9a6074d00445d520ca5c9f913cefdbf4828356255214e42
exifinterface|$G/androidx/exifinterface/exifinterface/1.3.6/exifinterface-1.3.6.aar|1804105e9e05fdd8f760413bad5de498c381aa329f4f9d94c851bc891ac654c6
guava|$C/com/google/guava/guava/33.0.0-android/guava-33.0.0-android.jar|640535014a304c50221abad19d6b22a096f13119c7c447a655cc1e009a32208d
failureaccess|$C/com/google/guava/failureaccess/1.0.2/failureaccess-1.0.2.jar|8a8f81cf9b359e3f6dfa691a1e776985c061ef2f223c9b2c80753e1b458e8064
"
# Windows curl gives up when the CA's revocation server is offline
REVOKE=; case "$(uname -s 2>/dev/null)" in MINGW*|MSYS*|CYGWIN*) REVOKE=--ssl-revoke-best-effort ;; esac
mkdir -p libs out/libs
for line in $LIBS; do
  IFS='|' read -r name url sum <<< "$line"
  [ -f "libs/$name.jar" ] && continue
  f="out/libs/${url##*/}"
  curl -fsSL --retry 3 $REVOKE -o "$f" "$url"
  got="$(sha256sum "$f" | cut -d' ' -f1)"
  if [ -z "$sum" ]; then echo "$name $got (not pinned)"
  elif [ "$got" != "$sum" ]; then echo "$name: SHA-256 $got, expected $sum. Not used." >&2; rm -f "$f"; exit 1; fi
  case "$f" in
    *.aar) (cd out/libs && rm -rf x && mkdir x && cd x && "${JAVA_HOME:+$JAVA_HOME/bin/}jar" xf "../${url##*/}" classes.jar) \
             && mv out/libs/x/classes.jar "libs/$name.jar" ;;
    *) mv "$f" "libs/$name.jar" ;;
  esac
done
echo "libs/ ready ($(ls libs | wc -l) jars)"
