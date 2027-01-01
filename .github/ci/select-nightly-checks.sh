#!/usr/bin/env bash
# Picks the nightly checks one run of nightly-checks.yml runs and writes them as the checks job's matrix: one entry
# per job, {"name", "group", "timeout", "classes"}, with classes in surefire includesFile form. A group with no check
# to run has no job, and docker-e2e has several when it runs more than SPLIT_OVER checks (see "The docker-e2e split").
#
# Groups:
#   docker-runner  the EMR Docker runner checks, named in RUNNER below
#   emr-apps       the checks of the servers an EMR cluster runs for its applications, named in APPS below
#   docker-e2e     *DockerNightlyIntegrationTest: container end-to-end checks moved out of the pull request shards
#   standard       every other *NightlyIntegrationTest
#
# On a schedule or on demand every check runs, which is also the backstop for anything the pull request rules below
# miss. On a pull request ($BASE names the commit it is compared with), these run:
#   - the nightly checks it adds or changes;
#   - for each service whose src/main package (services/<svc>/) it changes, the docker-e2e checks under
#     services/<svc>/ in src/test, the docker-e2e checks that import io.floci.aws.services.<svc>, less the ones
#     SETUP_ONLY names for that service, and the ones CONSUMERS names for it;
#   - the DNS docker-e2e checks when it changes core/common/dns;
#   - for each src/test/java class it changes (including a nightly base class), the docker-e2e checks that name
#     that class;
#   - for a change to core/common/docker, an image setting, nightly-checks.yml, run-nightly-checks.sh, this script or
#     nightly_change_scope.py, what the latter says it reaches: some services, a service's checks of every group, one
#     group, every docker-e2e check or every check. Its header lists those rules.
#
# Writes matrix=<json> to $GITHUB_OUTPUT, or prints it when that is unset. Needs jq, and git and python3 for $BASE. To
# see what a branch selects: BASE=$(git merge-base origin/main HEAD) .github/ci/select-nightly-checks.sh
set -euo pipefail

RUNNER='/(EmrDockerRunner|EmrClusterShrink|EmrContainersSpark|EmrContainersGateway|EmrTrino)NightlyIntegrationTest$'
APPS='/(EmrZeppelin|EmrOozie|EmrHue|EmrJupyterHub)NightlyIntegrationTest$'
DOCKER_E2E='DockerNightlyIntegrationTest$'
# A docker-e2e job runs its checks one after another, so they are split: one job per SPLIT_OVER checks, at most SPLIT
# jobs. Each job pays about seven minutes for setup and compilation, so a small selection stays in one job; the cap
# keeps a run well inside the repository's limit of concurrent jobs.
SPLIT_OVER=40
SPLIT=4
MAIN=src/main/java/io/floci/aws
TESTS=io/floci/aws
# <service>:<regex over a docker-e2e check's class path>, for checks that exercise a service without importing it.
CONSUMERS=(
    # Protected/shared DNS guests inherit service calls from their base test, so imports alone miss them.
    'ec2:/core/common/dns/(Ec2|Ecs).*PrivateDnsGuestDockerNightlyIntegrationTest$'
    'ecs:/core/common/dns/Ecs.*PrivateDnsGuestDockerNightlyIntegrationTest$'
    'route53:/core/common/dns/(Ec2|Ecs).*PrivateDnsGuestDockerNightlyIntegrationTest$'
    'cloudmap:/core/common/dns/(Ec2|Ecs).*PrivateDnsGuestDockerNightlyIntegrationTest$'
    # Redshift Spectrum and UNLOAD to Parquet run their SQL on floci-duck (services/floci/duck).
    'floci:/services/redshift/(RedshiftSpectrum(RoleChain)?|RedshiftUnloadParquet)DockerNightlyIntegrationTest$'
    # These CUR checks write their report's Parquet through floci-duck under the report owner's account.
    'floci:/services/cur/Cur(DailyEmissionAccountIsolation|NonDefaultAccountEmission)DockerNightlyIntegrationTest$'
    # Redshift Serverless and the Redshift Data API, which Step Functions' redshiftdata tasks call, run on Redshift's
    # engine.
    'redshift:/services/(redshiftserverless/|stepfunctions/StepFunctionsRedshiftData)'
    # A state machine trains, deploys and invokes a model through Step Functions' sagemaker tasks.
    'stepfunctions:/services/sagemaker/SageMakerDockerNightlyIntegrationTest$'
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
    # A pod assumes its service account's role with IAM enforced, all through the STS and IAM APIs.
    'iam:/services/eks/EksIrsaDockerNightlyIntegrationTest$'
)
# <service>:<regex over a docker-e2e check's class path>, for checks that import a service only to set themselves up: a
# change to that service does not select them. A check that asserts what the service decides or issues does not belong
# here.
SETUP_ONLY=(
    # These create the role their cluster, job or endpoint has to name.
    'iam:/services/dms/Dms(MySql|Postgres)(Cdc)?ToRedshiftDockerNightlyIntegrationTest$'
    'iam:/services/eks/EksAutoMode(BlockStorage|Nodes)DockerNightlyIntegrationTest$'
    'iam:/services/glue/GlueRedshiftEtlDockerNightlyIntegrationTest$'
    'iam:/services/redshift/RedshiftFederated(Mysql|Postgres)DockerNightlyIntegrationTest$'
    'iam:/services/redshift/Redshift(Interceptor|S3AutoCopy)DockerNightlyIntegrationTest$'
)

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

(cd src/test/java && find . -name '*NightlyIntegrationTest.java' | sed 's|^\./||; s|\.java$||' | LC_ALL=C sort) \
    > "$work/all.txt"

# The checks of one group, from a list of checks on stdin.
in_group() {
    case "$1" in
        docker-runner) grep -E "$RUNNER" ;;
        emr-apps) grep -E "$APPS" ;;
        docker-e2e) grep -E "$DOCKER_E2E" ;;
        standard) grep -vE "$RUNNER|$APPS|$DOCKER_E2E" ;;
    esac || true
}

if [ -n "${BASE:-}" ]; then
    git diff --no-renames --name-only "$BASE" HEAD > "$work/changed.txt"
    python3 "$(dirname "${BASH_SOURCE[0]}")/nightly_change_scope.py" "$BASE" > "$work/scope.txt"
    in_group docker-e2e < "$work/all.txt" > "$work/e2e.txt"
    sed 's|^|src/test/java/|; s|$|.java|' "$work/e2e.txt" > "$work/e2e-sources.txt"
    {
        sed -n 's|^src/test/java/\(.*NightlyIntegrationTest\)\.java$|\1|p' "$work/changed.txt"
        if grep -qx everything "$work/scope.txt"; then
            cat "$work/all.txt"
        fi
        if grep -qx containers "$work/scope.txt"; then
            cat "$work/e2e.txt"
        fi
        sed -n 's/^group //p' "$work/scope.txt" | while read -r group; do
            in_group "$group" < "$work/all.txt"
        done
        # An image runs in its service's checks of every group: EMR's are none of docker-e2e.
        sed -n 's/^images //p' "$work/scope.txt" | while read -r svc; do
            grep "^$TESTS/services/$svc/" "$work/all.txt" || true
        done
        if grep -q "^$MAIN/core/common/dns/" "$work/changed.txt" || grep -qx dns "$work/scope.txt"; then
            grep '/core/common/dns/' "$work/e2e.txt" || true
        fi
        {
            sed -n "s|^$MAIN/services/\([^/]*\)/.*|\1|p" "$work/changed.txt"
            sed -nE 's/^(service|images) //p' "$work/scope.txt"
        } | LC_ALL=C sort -u | while read -r svc; do
            grep -E "^$TESTS/services/$svc/" "$work/e2e.txt" || true
            printf '%s\n' "${SETUP_ONLY[@]}" | sed -n "s/^$svc://p" > "$work/setup-only.txt"
            xargs grep -lE "^import (static )?io\.floci\.aws\.services\.$svc\." < "$work/e2e-sources.txt" \
                | sed 's|^src/test/java/||; s|\.java$||' | grep -vEf "$work/setup-only.txt" || true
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
else
    cp "$work/all.txt" "$work/selected.txt"
fi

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

# split_checks <list> <jobs>: writes the list's checks to job-1.txt, job-2.txt, ...
split_checks() {
    for ((job = 1; job <= $2; job++)); do
        : > "$work/job-$job.txt"
    done
    while read -r class; do
        printf '%s\t%s\n' "$(test_profile "$class")" "$class"
    done < "$1" | LC_ALL=C sort | awk -F '\t' -v jobs="$2" -v dir="$work" '
        { profile[NR] = $1; name[NR] = $2; size[$1]++ }
        END {
            for (i = 1; i <= NR; i++) {
                weight[i] = (profile[i] == "-") ? 1 : (size[profile[i]] > 1 ? 2 : 3)
                total += weight[i]
            }
            for (i = 1; i <= NR; i++) {
                print name[i] >> (dir "/job-" (int((before + weight[i] / 2) * jobs / total) + 1) ".txt")
                before += weight[i]
            }
        }'
}

# Timeouts in minutes: each job's checks run one after another, plus compilation, the image and the prefetch (see
# nightly-checks.yml). standard, docker-runner and emr-apps hold their checks' own bounds. The docker-e2e jobs are
# timed from three runs on 2026-12-22. All 170 classes (792 tests) took 57 to 64 minutes in one job, after seven minutes
# of setup and compilation and six to nine of Quarkus augmentation before the first class. The run that hit the
# 105-minute limit ran 133 of them in 37 minutes, as fast as the two complete runs (37 and 41 minutes for the same 133),
# and then waited 55 minutes for a hung Neo4j driver close: a hang, not slow checks. Cut into the jobs above, the
# slowest is estimated at 29 minutes, so 60 is twice that, and a hung check costs one job, not the run.
matrix='[]'
for entry in standard:359 docker-runner:359 emr-apps:221 docker-e2e:60; do
    group="${entry%%:*}"
    timeout="${entry##*:}"
    in_group "$group" < "$work/selected.txt" > "$work/$group.txt"
    count=$(wc -l < "$work/$group.txt" | tr -d ' ')
    echo "$group: $count nightly checks" >&2
    sed 's/^/  /' "$work/$group.txt" >&2
    jobs=1
    if [ "$group" = docker-e2e ] && [ "$count" -gt "$SPLIT_OVER" ]; then
        jobs=$(( (count + SPLIT_OVER - 1) / SPLIT_OVER ))
        [ "$jobs" -le "$SPLIT" ] || jobs=$SPLIT
    fi
    split_checks "$work/$group.txt" "$jobs"
    for ((job = 1; count > 0 && job <= jobs; job++)); do
        name="$group"
        [ "$jobs" -eq 1 ] || name="$group-$job"
        matrix="$(jq -c --arg n "$name" --arg g "$group" --argjson t "$timeout" --rawfile c "$work/job-$job.txt" \
            '. + [{name: $n, group: $g, timeout: $t, classes: ($c | split("\n") | map(select(length > 0)) | join(" "))}]' \
            <<< "$matrix")"
    done
done

if [ -n "${GITHUB_OUTPUT:-}" ]; then
    if [ "$matrix" = '[]' ]; then
        echo "::notice title=Nightly checks::This run selects no nightly check, so none ran."
    fi
    echo "matrix=$matrix" >> "$GITHUB_OUTPUT"
else
    echo "$matrix"
fi
