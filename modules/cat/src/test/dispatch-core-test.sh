#!/usr/bin/env bash
# Run from repository root. No server, network request, or real database is used.
set -euo pipefail
CP_FILE=${DISPATCH_CP_FILE:-modules/cat/target/dispatch-classpath.txt}
H2_JAR=${H2_JAR:-$HOME/.m2/repository/com/h2database/h2/1.4.200/h2-1.4.200.jar}
if [[ ! -f "$CP_FILE" || ! -f "$H2_JAR" ]]; then
  echo "Provide DISPATCH_CP_FILE (Maven dependency classpath) and H2_JAR (H2 1.4.200)." >&2
  exit 1
fi
if [[ -n "${JAVA_HOME:-}" ]]; then JAVA="$JAVA_HOME/bin/java"; JAVAC="$JAVA_HOME/bin/javac";
elif [[ -x /usr/libexec/java_home ]]; then JDK=$(/usr/libexec/java_home -v 17); JAVA="$JDK/bin/java"; JAVAC="$JDK/bin/javac";
else JAVA=java; JAVAC=javac; fi
OUT=$(mktemp -d "${TMPDIR:-/tmp}/dispatch-core-test.XXXXXX")
CP="modules/cat/target/classes:$(<"$CP_FILE"):$H2_JAR"
"$JAVAC" -cp "$CP" -d "$OUT" \
  modules/cat/src/main/java/com/jeesite/modules/cat/service/dispatch/{DispatchService,DispatchProperties,DispatchAccountConfig,DraftRequest,WcrMessageClient}.java \
  modules/cat/src/main/java/com/jeesite/modules/cat/dao/DispatchDao.java \
  modules/cat/src/main/java/com/jeesite/modules/cat/entity/{DispatchTaskDO,DispatchRows}.java \
  modules/cat/src/test/java/com/jeesite/modules/cat/service/dispatch/DispatchDatabaseTest.java
"$JAVA" -cp "$OUT:$CP" com.jeesite.modules.cat.service.dispatch.DispatchDatabaseTest
printf 'Isolated test classes retained at %s\n' "$OUT"
