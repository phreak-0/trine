#!/bin/bash
# Runs the helper of wireless debugging on this computer. usage: tests/shell.sh
cd "$(dirname "$0")/.."; w=$(mktemp -d); mkdir $w/bin $w/c; touch $w/app; export LOG=$w/log
javac -nowarn -d $w/c android/app/src/main/java/app/trine/Shell.java android/app/src/main/java/app/trine/ShellCall.java tests/java/app/trine/ShellTest.java 2>&1 | grep error
cat > $w/bin/any <<'X'
#!/bin/bash
n=$(basename $0); { echo -n "$n"; for x; do echo -n " [$x]"; done; echo; } >> $LOG
case "$n $*" in
  screencap*) [ -e $LOG.moving ] && { k=$(($(cat $LOG.n 2>/dev/null || echo 0) + 1)); echo $k > $LOG.n; python3 -c "import sys,struct;sys.stdout.buffer.write(struct.pack('<4i',36,64,1,0)+bytes([min(6,$k)*20])*9216)"; exit; }; python3 -c "import sys,struct;sys.stdout.buffer.write(struct.pack('<4i',2,3,1,0)+bytes(24))";;
  "input tap 99 99") echo "java.lang.SecurityException: Injecting input events requires the caller to have the INJECT_EVENTS permission.";;
  "dumpsys activity activities") echo "  topResumedActivity=ActivityRecord{1a2b u0 com.example.shop/.Main t12}";;
  "dumpsys input_method") echo "    inputType=0x81 imeOptions=0x6";;
  "cmd activity start"*) echo "Starting: Intent";;
  monkey*) echo "Events injected: 1";;
esac
X
chmod +x $w/bin/any; for n in screencap input dumpsys monkey cmd appops; do ln -s any $w/bin/$n; done
PATH=$w/bin:$PATH java -cp $w/c app.trine.Shell 28123 secret-1 $w/app & h=$!
java -cp $w/c app.trine.ShellTest 28123 secret-1 $w/app $w/log; r=$?; kill $h 2>/dev/null; exit $r
