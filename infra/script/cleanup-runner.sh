#!/usr/bin/env bash
set -euo pipefail

fail() { printf '%s\n' "$*" >&2; exit 1; }

apply=0
clear_ci_caches=0
for arg in "$@"; do
  case "$arg" in
    --apply) apply=1 ;;
    --clear-ci-caches) clear_ci_caches=1 ;;
    *) fail "사용법: sudo bash cleanup-runner.sh [--apply] [--clear-ci-caches]" ;;
  esac
done
(( EUID == 0 )) || fail "sudo bash로 실행하세요."

runner_units=(
  actions.runner.<github_org>-project3-team02-pickoff-app.team02-admin.service
  actions.runner.<github_org>-project3-team02-pickoff-infra.team02-admin.service
)
app_work=/home/ssm-user/actions-runner/_work/project3-team02-pickoff-app/project3-team02-pickoff-app
infra_work=/home/ssm-user/runner/actions-runner/_work/project3-team02-pickoff-infra/project3-team02-pickoff-infra

shopt -s nullglob
cache_dirs=(
  "$app_work/.cache/trivy"
  "$infra_work"/environments/prod/*/.terraform/providers
)

unset DOCKER_HOST DOCKER_CONTEXT
docker_cmd=(docker --host unix:///var/run/docker.sock)
paused_units=()

require_idle_runners() {
  local result=0
  pgrep -x Runner.Worker >/dev/null || result=$?
  case "$result" in
    0) fail "CI 작업이 진행 중입니다. 완료된 뒤 다시 실행하세요." ;;
    1) return 0 ;;
    *) fail "러너 작업 상태를 확인할 수 없습니다." ;;
  esac
}

resume_runners() {
  local exit_status=$?
  local unit
  trap - EXIT
  trap '' HUP INT TERM

  if [[ -z "${paused_units[0]:-}" ]]; then
    exit "$exit_status"
  fi

  for unit in "${paused_units[@]}"; do
    if systemctl thaw "$unit"; then
      printf '러너 재개 완료 %s\n' "$unit"
    else
      printf '러너 재개 실패. sudo systemctl thaw %s\n' "$unit" >&2
      exit_status=1
    fi
  done
  exit "$exit_status"
}

wait_until_frozen() {
  local unit=$1
  local attempt
  for (( attempt = 0; attempt < 25; attempt++ )); do
    if [[ "$(systemctl show -p FreezerState --value "$unit")" == frozen ]]; then
      return 0
    fi
    sleep 0.2
  done
  fail "러너 일시 정지 상태를 확인할 수 없습니다. $unit"
}

if (( apply )); then
  exec 9>/run/lock/pickoff-runner-cleanup.lock
  flock -n 9 || fail "다른 정리 작업이 실행 중입니다."
  [[ "$(stat -fc %T /sys/fs/cgroup)" == cgroup2fs ]] ||
    fail "러너 일시 정지에는 cgroup v2가 필요합니다."
  require_idle_runners

  trap resume_runners EXIT
  trap 'exit 129' HUP
  trap 'exit 130' INT
  trap 'exit 143' TERM

  for unit in "${runner_units[@]}"; do
    [[ "$(systemctl show -p LoadState --value "$unit")" == loaded ]] ||
      fail "러너 서비스를 확인할 수 없습니다. $unit"
    case "$(systemctl show -p ActiveState --value "$unit")" in
      inactive) continue ;;
      active) ;;
      *) fail "러너 서비스가 상태 전환 중입니다. $unit" ;;
    esac
    case "$(systemctl show -p FreezerState --value "$unit")" in
      frozen) continue ;;
      running) ;;
      *) fail "러너 일시 정지 상태를 확인할 수 없습니다. $unit" ;;
    esac

    paused_units+=("$unit")
    systemctl freeze "$unit"
    wait_until_frozen "$unit"
  done

  require_idle_runners
fi

df -hT /
"${docker_cmd[@]}" system df

printf '\n24시간 이상 지난 CI 이미지 후보\n'
cutoff=$(date -d '24 hours ago' +%s)
images=$("${docker_cmd[@]}" image ls --format '{{.Repository}}|{{.Tag}}')

while IFS='|' read -r repository tag; do
  case "$repository" in
    pickoff-app|*.dkr.ecr.ap-northeast-2.amazonaws.com/team02/pickoff) ;;
    *) continue ;;
  esac
  [[ "$tag" =~ ^[0-9a-f]{7,40}$ ]] || continue

  ref="$repository:$tag"
  details=$("${docker_cmd[@]}" image inspect --format '{{.Id}} {{.Created}}' "$ref")
  read -r image_id created_at <<< "$details"
  created_epoch=$(date -d "$created_at" +%s)
  (( created_epoch < cutoff )) || continue

  containers=$("${docker_cmd[@]}" ps -aq --filter "ancestor=$image_id")
  [[ -z "$containers" ]] || continue

  printf '  %s\n' "$ref"
  if (( apply )); then
    "${docker_cmd[@]}" image rm --no-prune "$ref"
  fi
done <<< "$images"

printf '\n재다운로드 가능한 CI 캐시 (--clear-ci-caches)\n'
for dir in "${cache_dirs[@]}"; do
  [[ -d "$dir" ]] || continue
  [[ "$(realpath -e -- "$dir")" == "$dir" ]] ||
    fail "캐시 경로가 심볼릭 링크를 포함합니다. $dir"
  du -xsh -- "$dir"

  if (( apply && clear_ci_caches )); then
    runuser -u ssm-user -- find -P "$dir" -xdev -mindepth 1 -delete
  fi
done

if (( apply )); then
  "${docker_cmd[@]}" builder prune --all --filter 'until=24h' --force
  printf '\n정리 후 사용량\n'
  df -hT /
  "${docker_cmd[@]}" system df
fi