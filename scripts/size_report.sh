#!/usr/bin/env bash
set -uo pipefail
f="$1"
label="${2:-$(basename "$f")}"
report="$(mktemp)"
{
  echo "## Size report: $label"
  echo
  echo "File size: $(stat -c %s "$f") bytes ($(du -h "$f" | cut -f1))"
  echo
  echo "### Uncompressed vs compressed by top-level group"
  unzip -v "$f" | awk 'NR>3 && NF>=8 && $1 ~ /^[0-9]+$/ {
    n=$NF; split(n, p, "/"); g=p[1]; if (g=="base" || g=="lib") g=p[1] "/" p[2]; if (p[1]=="base" && p[2]=="lib") g="base/lib/" p[3];
    if (p[1]=="lib") g="lib/" p[2];
    un[g]+=$1; co[g]+=$3
  } END { for (g in un) printf "%12d %12d  %s\n", co[g], un[g], g }' | sort -rn | awk 'BEGIN{print "  compressed   uncompressed  group"} {print}'
  echo
  echo "### 30 largest entries (compressed bytes)"
  unzip -v "$f" | awk 'NR>3 && NF>=8 && $1 ~ /^[0-9]+$/ {printf "%12d %12d  %s\n", $3, $1, $NF}' | sort -rn | head -30
  echo
  echo "### Native libraries"
  unzip -v "$f" | awk '$NF ~ /\.so$/ {printf "%12d %12d  %s\n", $3, $1, $NF}' | sort -rn
  echo
  echo "### Dex files"
  unzip -v "$f" | awk '$NF ~ /\.dex$/ {printf "%12d %12d  %s\n", $3, $1, $NF}'
  echo
  echo "### Assets and resources (top 20)"
  unzip -v "$f" | awk '$NF ~ /(^|\/)(assets|res)\// {printf "%12d %12d  %s\n", $3, $1, $NF}' | sort -rn | head -20
} > "$report" 2>&1
if [[ "$f" == *.apk ]]; then
  at="$(ls "${ANDROID_HOME:-/nonexistent}"/cmdline-tools/*/bin/apkanalyzer 2>/dev/null | tail -n1 || true)"
  if [[ -n "${at:-}" ]]; then
    {
      echo
      echo "### apkanalyzer summary"
      "$at" apk summary "$f" 2>&1 || true
      echo
      echo "### apkanalyzer download size"
      "$at" apk download-size "$f" 2>&1 || true
      echo
      "$at" apk file-size "$f" 2>&1 || true
    } >> "$report"
  fi
fi
cat "$report"
if [[ -n "${GITHUB_STEP_SUMMARY:-}" ]]; then
  { echo '```'; cat "$report"; echo '```'; } >> "$GITHUB_STEP_SUMMARY"
fi
