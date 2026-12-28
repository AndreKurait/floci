#!/usr/bin/env bash
# Picks the nightly checks one run of nightly-checks.yml runs and writes them as the checks job's matrix: one entry
# per group that has a check to run, {"group", "timeout", "classes"}, with classes in surefire includesFile form.
#
# Groups:
#   docker-runner  the EMR Docker runner checks, named in RUNNER below
#   emr-apps       the checks of the servers an EMR cluster runs for its applications, named in APPS below
#   docker-e2e-N   *DockerNightlyIntegrationTest: container end-to-end checks moved out of the pull request shards,
#                  split over jobs docker-e2e-1, docker-e2e-2, ... (see "The docker-e2e split" below)
#   standard       every other *NightlyIntegrationTest
#
# On a schedule or on demand every check runs, which is also the backstop for anything the pull request rules below
# miss. On a pull request ($PR set), every check runs when the pull request changes nightly-checks.yml, this script
# or its test, or run-nightly-checks.sh or its test; otherwise these run:
#   - the nightly checks it adds or changes;
#   - for each service whose src/main package (services/<svc>/) it changes, the docker-e2e checks under
#     services/<svc>/ in src/test, the docker-e2e checks that import io.floci.aws.services.<svc>, and the ones
#     CONSUMERS names for that service;
#   - the DNS docker-e2e checks when it changes core/common/dns;
#   - every docker-e2e check when it changes core/common/docker, or changes an image pin: a changed line that mentions
#     "image" in application.yml (main or test) or under config/, or one of those files with no patch from GitHub;
#   - for each src/test/java class it changes (including a nightly base class), the docker-e2e checks that name that class.
#
# Writes matrix=<json> to $GITHUB_OUTPUT, or prints it when that is unset. Needs gh (for $PR) and jq.
# SELECT_NIGHTLY_FILES, when set, names a JSON array of {filename, patch} read in place of the pull request's files
# (test_select_nightly_checks.py).
set -euo pipefail

RUNNER='/(EmrDockerRunner|EmrClusterShrink|EmrContainersSpark|EmrContainersGateway|EmrTrino)NightlyIntegrationTest$'
APPS='/(EmrZeppelin|EmrOozie|EmrHue|EmrJupyterHub)NightlyIntegrationTest$'
DOCKER_E2E='DockerNightlyIntegrationTest$'
# The docker-e2e split: one job per E2E_CLASSES_PER_JOB checks, at most E2E_MAX_JOBS jobs. Each job pays about seven
# minutes for setup and compilation, so a small selection stays in one job; the cap keeps a run well inside the
# fork's concurrent job limit.
E2E_CLASSES_PER_JOB=40
E2E_MAX_JOBS=4
E2E_TIMEOUT=60
MAIN=src/main/java/io/floci/aws
TESTS=io/floci/aws
IMAGE_PINS='^(src/(main|test)/resources/application\.yml|src/main/java/io/floci/aws/config/.*)$'
# <service>:<regex over a docker-e2e check's class path>, for checks that exercise a service without importing it.
CONSUMERS=(
    # Protected/shared DNS guests inherit service calls from their base test, so imports alone miss them.
    'ec2:/core/common/dns/(Ec2|Ecs).*PrivateDnsGuestDockerNightlyIntegrationTest$'
    'ecs:/core/common/dns/Ecs.*PrivateDnsGuestDockerNightlyIntegrationTest$'
    'route53:/core/common/dns/(Ec2|Ecs).*PrivateDnsGuestDockerNightlyIntegrationTest$'
    'cloudmap:/core/common/dns/(Ec2|Ecs).*PrivateDnsGuestDockerNightlyIntegrationTest$'
    # Redshift Spectrum and UNLOAD to Parquet run their SQL on floci-duck (services/floci/duck).
    'floci:/services/redshift/(RedshiftSpectrum|RedshiftUnloadParquet)DockerNightlyIntegrationTest$'
    # These CUR checks write their report's Parquet through floci-duck under the report owner's account.
    'floci:/services/cur/Cur(DailyEmissionAccountIsolation|NonDefaultAccountEmission)DockerNightlyIntegrationTest$'
    # Redshift Serverless and the Redshift Data API, which Step Functions' redshiftdata tasks call, run on Redshift's
    # engine.
    'redshift:/services/(redshiftserverless/|stepfunctions/StepFunctionsRedshiftData)'
    # Redshift auto-copy follows S3 event notifications, and EMR Serverless Hive keeps its tables on S3.
    's3:/services/(redshift/RedshiftS3AutoCopy|emrserverless/EmrServerlessHive)DockerNightlyIntegrationTest$'
    # These CUR checks assert S3's per-account storage through its REST API.
    's3:/services/cur/Cur(DailyEmissionAccountIsolation|NonDefaultAccountEmission)DockerNightlyIntegrationTest$'
    # A function reaches the AppConfig agent through the Lambda launcher's relay, and this check drives it only
    # through the Lambda API.
    'lambda:/services/appconfig/AppConfigAgentDockerNightlyIntegrationTest$'
    # Which VPCs reach an internal load balancer and a cache, made through their APIs.
    'elbv2:/services/ec2/VpcListenersDockerNightlyIntegrationTest$'
    'elasticache:/services/ec2/VpcListenersDockerNightlyIntegrationTest$'
    # A stack's EKS cluster and node group are made by CloudFormation, which this check drives through its API.
    'cloudformation:/services/eks/EksStackDockerNightlyIntegrationTest$'
)

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

(cd src/test/java && find . -name '*NightlyIntegrationTest.java' | sed 's|^\./||; s|\.java$||' | LC_ALL=C sort) \
    > "$work/all.txt"

if [ -n "${PR:-}" ]; then
    if [ -n "${SELECT_NIGHTLY_FILES:-}" ]; then
        cp "$SELECT_NIGHTLY_FILES" "$work/files.json"
    else
        # The files API pages up to 3000 files; gh pr diff refuses a diff of more than 300.
        gh api --paginate "repos/$GITHUB_REPOSITORY/pulls/$PR/files" --jq '.[] | {filename, patch}' \
            | jq -s . > "$work/files.json"
    fi
    jq -r '.[].filename' "$work/files.json" > "$work/changed.txt"
    grep -E "$DOCKER_E2E" "$work/all.txt" > "$work/e2e.txt" || true
    sed 's|^|src/test/java/|; s|$|.java|' "$work/e2e.txt" > "$work/e2e-sources.txt"
    # Changed lines (not the +++/--- file headers) that mention an image, or "unknown" for a file with no patch.
    pins="$(jq -r --arg re "$IMAGE_PINS" '.[] | select(.filename | test($re))
        | if .patch == null then "unknown"
          else .patch | split("\n") | map(select(test("^[-+]") and (test("^(\\+\\+\\+|---) ") | not)
              and test("image"; "i"))) | .[] end' "$work/files.json")"
    selection='\.github/(workflows/nightly-checks\.yml|ci/(run-nightly-checks\.sh|select-nightly-checks\.sh|test_(run|select)_nightly_checks\.py))'
    if grep -qxE "$selection" "$work/changed.txt"; then
        cp "$work/all.txt" "$work/selected.txt"
    else
        {
            sed -n 's|^src/test/java/\(.*NightlyIntegrationTest\)\.java$|\1|p' "$work/changed.txt"
            if grep -q "^$MAIN/core/common/docker/" "$work/changed.txt" || [ -n "$pins" ]; then
                cat "$work/e2e.txt"
            fi
            if grep -q "^$MAIN/core/common/dns/" "$work/changed.txt"; then
                grep '/core/common/dns/' "$work/e2e.txt" || true
            fi
            sed -n "s|^$MAIN/services/\([^/]*\)/.*|\1|p" "$work/changed.txt" | LC_ALL=C sort -u | while read -r svc; do
                grep -E "^$TESTS/services/$svc/" "$work/e2e.txt" || true
                xargs grep -lE "^import (static )?io\.floci\.aws\.services\.$svc\." < "$work/e2e-sources.txt" \
                    | sed 's|^src/test/java/||; s|\.java$||' || true
                for consumer in "${CONSUMERS[@]}"; do
                    if [ "${consumer%%:*}" = "$svc" ]; then
                        grep -E "${consumer#*:}" "$work/e2e.txt" || true
                    fi
                done
            done
            # A src/test/java class's simple name; every test source is a top-level class, as ci.yml relies on.
            { grep -E '^src/test/java/.*\.java$' "$work/changed.txt" || true; } \
                | sed 's|.*/||; s|\.java$||' | LC_ALL=C sort -u | while read -r helper; do
                    xargs grep -lw "$helper" < "$work/e2e-sources.txt" | sed 's|^src/test/java/||; s|\.java$||' || true
                done
        } | LC_ALL=C sort -u | LC_ALL=C comm -12 "$work/all.txt" - > "$work/selected.txt"
    fi
else
    cp "$work/all.txt" "$work/selected.txt"
fi

grep -E "$RUNNER" "$work/selected.txt" > "$work/docker-runner.txt" || true
grep -E "$APPS" "$work/selected.txt" > "$work/emr-apps.txt" || true
grep -E "$DOCKER_E2E" "$work/selected.txt" > "$work/docker-e2e.txt" || true
grep -vE "$RUNNER|$APPS|$DOCKER_E2E" "$work/selected.txt" > "$work/standard.txt" || true

# The docker-e2e split. A check's Quarkus test profile is the class its own @TestProfile names, or "-" for the default
# profile. Quarkus boots the application again whenever the profile changes, and quarkus-junit's class orderer runs the
# classes of one profile back to back. The checks are sorted by profile, then name, and cut into consecutive slices, one
# per job, so a profile shares a job unless it straddles a cut, and every check lands in exactly one job, the same one
# for the same selection. A slice holds equal weight, not an equal count, because the checks differ in cost: of the
# 170 classes timed in three runs on 2026-12-22 (each one's slowest time), those on the default profile averaged
# 14 seconds, those on a profile several checks share 23 and those on a profile of their own 48, so the weights are
# 1, 2 and 3.
test_profile() {
    local profile
    profile="$(sed -nE 's/^[[:space:]]*@TestProfile\(([A-Za-z0-9_.]+)\.class\).*/\1/p' "src/test/java/$1.java" | head -n 1)"
    echo "${profile:--}"
}

e2e_count=$(wc -l < "$work/docker-e2e.txt" | tr -d ' ')
e2e_jobs=$(( (e2e_count + E2E_CLASSES_PER_JOB - 1) / E2E_CLASSES_PER_JOB ))
if [ "$e2e_jobs" -gt "$E2E_MAX_JOBS" ]; then
    e2e_jobs="$E2E_MAX_JOBS"
fi
while read -r class; do
    printf '%s\t%s\n' "$(test_profile "$class")" "$class"
done < "$work/docker-e2e.txt" | LC_ALL=C sort > "$work/docker-e2e-by-profile.txt"
for ((job = 1; job <= e2e_jobs; job++)); do
    : > "$work/docker-e2e-$job.txt"
done
awk -F '\t' -v jobs="$e2e_jobs" -v dir="$work" '
    { profile[NR] = $1; name[NR] = $2; size[$1]++ }
    END {
        for (i = 1; i <= NR; i++) {
            weight[i] = (profile[i] == "-") ? 1 : (size[profile[i]] > 1 ? 2 : 3)
            total += weight[i]
        }
        for (i = 1; i <= NR; i++) {
            print name[i] >> (dir "/docker-e2e-" (int((before + weight[i] / 2) * jobs / total) + 1) ".txt")
            before += weight[i]
        }
    }' "$work/docker-e2e-by-profile.txt"

# Timeouts in minutes: each group's checks run one after another, plus compilation, the image and the prefetch (see
# nightly-checks.yml). standard, docker-runner and emr-apps hold their checks' own bounds. The docker-e2e jobs are
# timed from three runs on 2026-12-22. All 170 classes (792 tests) took 57 to 64 minutes in one job, after seven minutes of setup and
# compilation and six to nine of Quarkus augmentation before the first class. The run that hit the 105-minute limit
# ran 133 of them in 37 minutes, as fast as the two complete runs (37 and 41 minutes for the same 133), and then waited
# 55 minutes for a hung Neo4j driver close: a hang, not slow checks. Cut into the jobs above, the slowest is estimated
# at 29 minutes, so 60 is twice that, and a hung check costs one job, not the run.
entries=(standard:359 docker-runner:359 emr-apps:221)
for ((job = 1; job <= e2e_jobs; job++)); do
    entries+=("docker-e2e-$job:$E2E_TIMEOUT")
done
matrix='[]'
for entry in "${entries[@]}"; do
    group="${entry%%:*}"
    timeout="${entry##*:}"
    count=$(wc -l < "$work/$group.txt" | tr -d ' ')
    echo "$group: $count nightly checks" >&2
    sed 's/^/  /' "$work/$group.txt" >&2
    if [ "$count" -gt 0 ]; then
        matrix="$(jq -c --arg g "$group" --argjson t "$timeout" --rawfile c "$work/$group.txt" \
            '. + [{group: $g, timeout: $t, classes: ($c | split("\n") | map(select(length > 0)) | join(" "))}]' \
            <<< "$matrix")"
    fi
done

if [ -n "${GITHUB_OUTPUT:-}" ]; then
    if [ "$matrix" = '[]' ]; then
        echo "::notice title=Nightly checks::This run selects no nightly check, so none ran."
    fi
    echo "matrix=$matrix" >> "$GITHUB_OUTPUT"
else
    echo "$matrix"
fi
