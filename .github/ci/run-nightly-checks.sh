#!/usr/bin/env bash
# Runs a nightly group's checks, the classes named in nightly.txt, and keeps the group's results when one hangs.
#
# A hung class used to hold the whole job until its timeout cancelled it, and a cancelled job uploads nothing, so the
# reports of every class that had finished were lost with the log. Three limits now end a hang before the job's own:
#   - NightlyClassWatchdog (a test-side listener, on when CLASS_TIMEOUT_MINUTES is above zero) halts the test JVM
#     when one class runs past that limit, and writes nightly-hung-class.txt: the class, the reason, a thread dump.
#   - -Dsurefire.timeout ends the test JVM $RESERVE_SECONDS before the job's timeout.
#   - coreutils timeout ends Maven itself a little after that, with its children: surefire's timeout once failed to
#     end the step (nightly 51196189534, docker-e2e-3, cancelled after the full hour with nothing kept).
# After a hang the classes that neither finished nor hung run again, up to MAX_PASSES passes in all, so one hung class
# costs its own result and not the rest of its group. The script still fails when a class hung.
#
# Needs JOB_TIMEOUT_MINUTES (the job's timeout) and JOB_STARTED (when the job started, in epoch seconds). Optional:
#   MAVEN_OFFLINE      "-o" to run Maven offline
#   CLASS_TIMEOUT_MINUTES  the per-class limit, 0 or unset for none
#   NIGHTLY_CLASSES    the file of class names, one per line (default nightly.txt)
#   MVNW, RESERVE_SECONDS, TIMEOUT_GRACE_SECONDS, MAX_PASSES, SUREFIRE_REPORTS    defaults below; the tests set them
# Writes nightly-pass-N.txt (the classes of pass N), nightly-hung.txt (the classes that hung, one per line) and
# nightly-hung-class-N.txt in the reports directory (pass N's thread dump).
set -u

: "${JOB_TIMEOUT_MINUTES:?the job timeout in minutes}"
: "${JOB_STARTED:?when the job started, in epoch seconds}"
classes="${NIGHTLY_CLASSES:-nightly.txt}"
mvnw="${MVNW:-./mvnw}"
reports="${SUREFIRE_REPORTS:-target/surefire-reports}"
reserve="${RESERVE_SECONDS:-600}"
grace="${TIMEOUT_GRACE_SECONDS:-90}"
max_passes="${MAX_PASSES:-3}"
report=nightly-hung-class.txt

# The classes of list $1 that have no surefire report yet and are not class $2, in the includesFile form.
unfinished() {
    local entry name
    while IFS= read -r entry; do
        [ -n "$entry" ] || continue
        name="${entry//\//.}"
        [ "$name" = "$2" ] && continue
        [ -f "$reports/$name.txt" ] && continue
        printf '%s\n' "$entry"
    done < "$1"
}

count() {
    wc -l < "$1" | tr -d ' '
}

cp "$classes" nightly-pass-1.txt
: > nightly-hung.txt
failed=0
pass=1
while :; do
    list="nightly-pass-$pass.txt"
    budget=$(( JOB_TIMEOUT_MINUTES * 60 - ($(date +%s) - JOB_STARTED) - reserve ))
    need=300
    [ "$pass" -eq 1 ] && need=60
    if [ "$budget" -lt "$need" ]; then
        echo "::error title=Nightly checks out of time::$(count "$list") checks did not run, $budget seconds were left"
        failed=1
        break
    fi

    rm -f "$reports/$report"
    timeout --kill-after=60 "$(( budget + grace ))" "$mvnw" surefire:test -B ${MAVEN_OFFLINE:-} \
        -Dsurefire.timeout="$budget" \
        -Dsurefire.includesFile="$PWD/$list" \
        -DfailIfNoTests=true \
        -Dnightly.checks.enabled=true \
        -Dnightly.checks.floci-image=floci/floci:nightly-check \
        -Dnightly.class.timeout.minutes="${CLASS_TIMEOUT_MINUTES:-0}"
    status=$?
    if [ "$status" -ne 0 ]; then
        failed=1
    fi
    if [ "$status" -eq 124 ] || [ "$status" -eq 137 ]; then
        echo "::error title=Nightly checks timed out::Maven was still running $(( budget + grace )) seconds in" \
            "and was stopped (exit status $status); $(count "$list") checks were in pass $pass"
        break
    fi

    [ -f "$reports/$report" ] || break
    hung="$(sed -n 's/^class=//p' "$reports/$report" | head -n 1)"
    reason="$(sed -n 's/^reason=//p' "$reports/$report" | head -n 1)"
    mv "$reports/$report" "$reports/nightly-hung-class-$pass.txt"
    printf '%s\n' "$hung" >> nightly-hung.txt
    failed=1
    if [ "$hung" = none ]; then
        echo "::error title=Nightly checks went quiet::$reason"
    else
        echo "::error title=Nightly check hung::$hung: $reason"
    fi
    echo "The thread dump is nightly-hung-class-$pass.txt in the uploaded reports."
    [ "$pass" -lt "$max_passes" ] || break

    next="nightly-pass-$(( pass + 1 )).txt"
    unfinished "$list" "$hung" > "$next"
    [ -s "$next" ] || break
    if [ "$(count "$next")" -ge "$(count "$list")" ]; then
        echo "::error title=Nightly checks made no progress::pass $pass finished no check and named none that hung"
        break
    fi
    echo "Running the $(count "$next") checks that did not finish, without $hung."
    pass=$(( pass + 1 ))
done
exit "$failed"
