#!/usr/bin/env bash
# Guards against "config exposed, never consumed".
#
# Every public field in the Carpet compat config modules must either
#   a) be read somewhere outside its own declaration (NMS patch, generated tree,
#      framework code, or an in-class accessor), or
#   b) be explicitly listed in scripts/carpet_protocol_only_allowlist.txt because the
#      behaviour already exists unconditionally and the rule is a pure compat flag.
#
# A new rule that is wired to nothing therefore fails CI instead of silently pretending
# to work (the failure mode that produced farmlandTrampledDisabled / preventEndSpikeRespawn).
#
# Implementation note: one aggregated scan is used instead of per-field greps, otherwise the
# NMS tree makes this script take minutes.
# Runs on any bash with GNU grep (CI ubuntu runners and Windows git-bash alike):
#   bash scripts/check_carpet_config_refs.sh
set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MOD_DIR="$ROOT/mili-server/src/main/java/fun/bm/mili/carpet/config/modules"
ALLOW="$ROOT/scripts/carpet_protocol_only_allowlist.txt"

SEARCH_DIRS=(
  "$ROOT/mili-server/src/main/java"
  "$ROOT/mili-server/src/minecraft/java"
  "$ROOT/mili-server/minecraft-patches/features"
  "$ROOT/mili-server/paper-patches/features"
)
CARPET_PKG="$ROOT/mili-server/src/main/java/fun/bm/mili/carpet"

[ -d "$MOD_DIR" ] || { echo "FAIL: config dir not found: $MOD_DIR"; exit 1; }
[ -f "$ALLOW" ] || { echo "FAIL: allowlist missing: $ALLOW"; exit 1; }

# ---- collect declared fields -------------------------------------------------------------
declare -a CLASSES=() FIELDS=()
for file in "$MOD_DIR"/*.java; do
  cls="$(basename "$file" .java)"
  mapfile -t class_fields < <(grep -oP 'public static (final )?[A-Za-z0-9_<>,\[\]. ]+?\s+\K[A-Za-z_][A-Za-z0-9_]*(?=\s*=)' "$file")
  for fld in "${class_fields[@]}"; do
    CLASSES+=("$cls")
    FIELDS+=("$fld")
  done
done
checked=${#FIELDS[@]}
[ "$checked" -gt 0 ] || { echo "FAIL: no config fields discovered in $MOD_DIR"; exit 1; }

# ---- one scan for qualified references (ClassName.field) ----------------------------------
qualified_pattern=""
for i in "${!FIELDS[@]}"; do
  qualified_pattern+="${CLASSES[$i]}\.${FIELDS[$i]}|"
done
qualified_pattern="${qualified_pattern%|}"

declare -A QUALIFIED=()
while read -r count ref; do
  [ -n "$ref" ] || continue
  QUALIFIED["$ref"]=$(( ${QUALIFIED["$ref"]:-0} + count ))
done < <(grep -rhoE "\b(${qualified_pattern})\b" "${SEARCH_DIRS[@]}" 2>/dev/null | sort | uniq -c | sed 's/^ *//')

# ---- one scan for bare-name use inside the whole carpet package ---------------------------
bare_pattern="$(IFS='|'; echo "${FIELDS[*]}")"
declare -A BARE=()
while read -r count ref; do
  [ -n "$ref" ] || continue
  BARE["$ref"]=$(( ${BARE["$ref"]:-0} + count ))
done < <(find "$CARPET_PKG" -name '*.java' -exec grep -h -v '@ConfigInfo' {} + 2>/dev/null | grep -oE "\b(${bare_pattern})\b" | sort | uniq -c | sed 's/^ *//')

# ---- verdict ------------------------------------------------------------------------------
problems=()
for i in "${!FIELDS[@]}"; do
  cls="${CLASSES[$i]}"
  fld="${FIELDS[$i]}"
  qualified="${QUALIFIED["${cls}.${fld}"]:-0}"
  bare="${BARE["$fld"]:-0}"

  file="$MOD_DIR/$cls.java"
  # In-class consumption, e.g. a normalized accessor reading the raw field. The @ConfigInfo
  # annotation quotes the rule name, so exclude it or every field looks self-consumed.
  internal="$(grep -v '@ConfigInfo' "$file" | grep -c "\b${fld}\b")"

  # No consumer at all: only the protocol registration (or nothing), no in-class accessor, and
  # no bare-name use outside the field's own declaration line (which always matches once).
  if [ "$qualified" -le 1 ] && [ "$internal" -le 1 ] && [ "$bare" -le 1 ]; then
    if ! grep -qxF "$fld" "$ALLOW"; then
      problems+=("$cls.$fld")
    fi
  fi
done

classes=$(find "$MOD_DIR" -maxdepth 1 -name '*.java' | wc -l)
echo "Checked $checked public config fields across $classes Carpet compat config classes."
if [ "${#problems[@]}" -eq 0 ]; then
  echo "OK: no unconsumed Carpet compat config fields outside the allowlist."
  exit 0
fi

echo "FAIL: these config fields have no consumer and are not in the allowlist:"
for p in "${problems[@]}"; do
  echo "  - $p"
done
echo "Wire them up, or add them to scripts/carpet_protocol_only_allowlist.txt with a reason."
exit 1
