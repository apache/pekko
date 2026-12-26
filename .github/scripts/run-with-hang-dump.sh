#!/usr/bin/env bash

# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

# Usage: run-with-hang-dump.sh <minutes> <command> [args...]
#
# Runs the command and exits with its status. If the command is still running
# after the given number of minutes, prints the threads of every JVM below it
# to the log, stops it and exits with 124. Keep the limit below the job's
# timeout-minutes: once the job times out, nothing can look at the JVMs any more.

set -euo pipefail

minutes="${1:?limit in minutes is required}"
shift
: "${1:?command is required}"

# Seconds between the two dumps. A thread that is stuck has the same stack in both.
dump_interval="${HANG_DUMP_INTERVAL:-15}"

# The processes that the command started, parents first. The watchdog is a child
# of this script too, so leave it out.
command_pids() {
  ps -e -o pid=,ppid= | awk -v root="$$" -v watchdog="$watchdog_pid" '
    { children[$2] = children[$2] " " $1 }
    END {
      queue[last = 1] = root
      for (first = 1; first <= last; first++) {
        count = split(children[queue[first]], pids, " ")
        for (i = 1; i <= count; i++)
          if (pids[i] != watchdog) { print pids[i]; queue[++last] = pids[i] }
      }
    }'
}

# Thread.print leaves out virtual threads. JDK 21 and later write them to a file.
print_virtual_threads() {
  local file
  file="$(mktemp -u)"
  if timeout 60 jcmd "$1" Thread.dump_to_file "$file" >/dev/null 2>&1; then
    awk -v RS= -v ORS='\n\n' '/^#[0-9]+ "[^\n]*" virtual/' "$file"
  fi
  rm -f "$file"
}

dump_threads() {
  local pid
  for pid in $(command_pids); do
    if [ "$(ps -p "$pid" -o comm=)" = java ]; then
      echo "::group::Threads of JVM $pid: $(ps -p "$pid" -o args= | cut -c 1-200)"
      if timeout 60 jcmd "$pid" Thread.print -l; then
        print_virtual_threads "$pid"
      else
        echo "JVM $pid did not answer"
      fi
      echo "::endgroup::"
    fi
  done
}

watchdog() {
  local pids
  watchdog_pid="$BASHPID"
  trap 'kill $(jobs -p) 2>/dev/null; exit 0' TERM
  sleep "${minutes}m" &
  wait "$!"

  # From here on, finish even though the command goes away.
  trap '' TERM
  echo "::warning::Still running after $minutes minutes, see the thread dumps in the log: $*"
  # Whatever goes wrong with a dump, the command must still be stopped.
  dump_threads || true
  sleep "$dump_interval"
  dump_threads || true

  mapfile -t pids < <(command_pids)
  # The command was only slow and has finished in the meantime, so its status counts.
  [ "${#pids[@]}" -gt 0 ] || exit 0
  echo "::error::Stopping the command, because it did not finish within $minutes minutes: $*"
  kill "${pids[@]}" || true
  sleep 10
  # The command can have started more processes since.
  mapfile -t -O "${#pids[@]}" pids < <(command_pids)
  kill -KILL "${pids[@]}" 2>/dev/null || true
  exit 124
}

watchdog "$@" &
watchdog_pid="$!"

status=0
"$@" || status="$?"

kill "$watchdog_pid" 2>/dev/null || true
wait "$watchdog_pid" || [ "$?" -ne 124 ] || status=124
exit "$status"
