#!/bin/bash
# Stands in for rm: files of the user go to a trash folder instead of disappearing.
t=/phone/.trine-trash/$(date +%Y-%m-%d); keep=(); for a in "$@"; do case "$a" in -*) keep+=("$a"); continue;; esac
p=$(realpath -m -- "$a"); case "$p" in /phone/.trine-trash*) /usr/bin/rm "${keep[@]}" -- "$a";; /phone|/phone/) echo "Not allowed"; exit 1;; /phone/*) [ -e "$p" ] || { echo "No such file: $a" >&2; continue; }; mkdir -p "$t"; mv -- "$p" "$t/$(date +%H%M%S)-$RANDOM-$(basename "$p")";; *) /usr/bin/rm "${keep[@]}" -- "$a";; esac; done
