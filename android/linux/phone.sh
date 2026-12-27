#!/bin/sh
# Lets an AI inside Trine ask the phone to do something. Trine carries it out and shows it in the chat.
if [ $# = 0 ] || [ "$1" = help ]; then cat <<'H'
phone info                                  battery, free space, time, model
phone apps                                  apps that can be opened
phone open-app NAME
phone open-url https://...                  the user confirms
phone alarm HH:MM [LABEL]
phone timer SECONDS [LABEL]
phone event TITLE "YYYY-MM-DD HH:MM" [MINUTES]   opens the calendar, the user saves
phone call NUMBER                           opens the dialer, the user calls
phone sms NUMBER TEXT                       opens the message, the user sends
phone share TEXT                            the user picks where
phone copy TEXT                             puts text on the clipboard
phone notify TEXT
phone maps PLACE
phone torch on|off
phone volume 0-100
phone settings [wifi|bluetooth|display|sound|battery|apps]
phone show FILE                             opens a file from /phone, or starts installing an .apk, which the user confirms
phone tool                                  programs that can be added: APK builder, EXE builder, Python, Node, Java, others
phone tool add NAME                         downloads one, if the job needs it. The phone asks the user first
H
exit 0; fi
d=/tmp/phone; [ -d $d ] || { echo "Phone access is off."; exit 1; }
i=$$; for a in "$@"; do printf '%s\0' "$a"; done > $d/$i.part; mv $d/$i.part $d/$i.req; n=0
while [ ! -f $d/$i.res ]; do sleep 0.2; n=$((n+1)); [ $n -gt 450 ] && { echo "The phone did not answer."; exit 1; }; done
cat $d/$i.res; unlink $d/$i.res
