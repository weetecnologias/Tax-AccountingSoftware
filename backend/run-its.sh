#!/bin/sh
# Runs the test classes in parallel groups, each with its own JVM and PostgreSQL container.
# Usage: sh run-its.sh            (all tests)     sh run-its.sh AuthIT,ClientIT   (one group)
mvn -o -B -q test-compile || exit 1
run() { mvn -o -B dependency:properties surefire:test -Dtest="$2" -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.reportsDirectory="target/group-$1" > "target/group-$1.log" 2>&1; }
if [ -n "$1" ]; then run one "$1"; grep -aE "Tests run:.*(Time|$)|ERROR.*(IT|Test)[.:]" target/group-one.log | sort -u | cut -c1-220 | head -60; grep -q "BUILD SUCCESS" target/group-one.log; exit; fi
ALL=$(find src/test/java -name '*IT.java' | xargs -n1 basename | sed 's/\.java//' | sort)
UNIT=$(find src/test/java -name '*Test.java' | xargs -n1 basename | sed 's/\.java//' | paste -sd,)
N=3; i=0; for g in 0 1 2; do eval "G$g="; done
for t in $ALL; do g=$((i % N)); eval "G$g=\"\$G$g\$t,\""; i=$((i+1)); done
G0="$G0$UNIT"
for g in 0 1 2; do eval "run $g \"\$G$g\"" & done; wait
grep -ahE "Tests run:.*[0-9]$|ERROR.*(IT|Test)[.:]" target/group-[012].log | sort -u | cut -c1-220 | head -60
[ "$(grep -l "BUILD SUCCESS" target/group-[012].log | wc -l)" -eq 3 ]
