#!/usr/bin/env bash
# karpenter-ctl.sh
# 관리용 EC2에서 ssm-user로 실행 - 인프라 중지 전 · 시작 후 Karpenter 컨트롤러 정지 · 재개
#   stop   : Karpenter 노드(NodeClaim) 0개 확인 → 컨트롤러 0 → stop-infra.sh 안내
#   start  : 관리형 노드 Ready 확인 → 컨트롤러 2 → 상태 출력
#   status : 현재 상태만 출력
# 컨트롤러가 없는 동안 남은 Karpenter 노드는 정리할 주체가 없으므로, 노드가 남아 있으면 아무것도 바꾸지 않고 멈춤
# Argo CD는 karpenter Deployment의 replicas를 비교에서 제외하므로 0 · 2 조정이 되돌려지지 않음
set -euo pipefail

NS=kube-system
DEPLOY=karpenter
SELECTOR=app.kubernetes.io/name=karpenter
REPLICAS=2
# 관리형 노드 그룹 desired 크기 (start-infra.sh 기준)
MANAGED_NODES=${MANAGED_NODES:-4}

fail() { printf '%s\n' "$*" >&2; exit 1; }
step() { printf '\n== [%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
usage() { fail "사용법: bash karpenter-ctl.sh {stop|start|status}"; }

[[ $# -eq 1 ]] || usage
(( EUID != 0 )) || fail "sudo 없이 ssm-user로 실행하세요. (kubectl 접속 설정이 ssm-user에 있음)"
kubectl -n "$NS" get deploy "$DEPLOY" >/dev/null 2>&1 ||
  fail "Karpenter Deployment를 찾을 수 없습니다. kubectl 접속과 Karpenter 설치 상태를 확인하세요."

nodeclaim_count() { kubectl get nodeclaims --no-headers 2>/dev/null | wc -l; }
controller_pod_count() { kubectl -n "$NS" get pods -l "$SELECTOR" --no-headers 2>/dev/null | wc -l; }

# 출력용 조회 - 하나가 실패해도 나머지는 계속 출력
show_status() {
  kubectl -n "$NS" get deploy "$DEPLOY" \
    -o custom-columns='DEPLOY:.metadata.name,DESIRED:.spec.replicas,READY:.status.readyReplicas' || true
  echo
  kubectl -n "$NS" get pods -l "$SELECTOR" -o wide || true
  echo
  kubectl get nodepool || true
  echo
  kubectl get nodeclaims -o wide || true
}

# 남은 Karpenter 노드와 그 위의 Pod(DaemonSet 제외), 인스턴스 ID 출력
show_karpenter_nodes() {
  local nc node id
  while read -r nc node id; do
    printf '\n- NodeClaim %s / 노드 %s / 인스턴스 %s\n' "$nc" "$node" "${id##*/}"
    [[ "$node" == "<none>" ]] && continue
    kubectl get pods -A --field-selector "spec.nodeName=$node" --no-headers \
      -o custom-columns='NS:.metadata.namespace,NAME:.metadata.name,OWNER:.metadata.ownerReferences[0].kind' |
      awk '$3 != "DaemonSet" {print "    " $1 "/" $2}'
  done < <(kubectl get nodeclaims --no-headers \
    -o custom-columns='NAME:.metadata.name,NODE:.status.nodeName,ID:.status.providerID')
}

case "$1" in
stop)
  step "1. Karpenter 노드(NodeClaim) 확인"
  if (( $(nodeclaim_count) > 0 )); then
    kubectl get nodeclaims -o wide
    printf '\nKarpenter 노드가 남아 있어 중단합니다. 노드별로 남은 Pod (DaemonSet 제외):\n'
    show_karpenter_nodes
    cat >&2 <<'EOF'

대응 순서
  1. 부하 시험 직후라면 5분(consolidateAfter) 뒤 다시 실행
  2. 그래도 남으면 kubectl delete nodeclaim <이름> 후 kubectl get nodeclaims -w 로 새로 생기는지 확인
  3. 계속 새로 생기면(관리형 노드에 자리 없음) 컨트롤러를 먼저 멈추고 로컬 AWS CLI로 인스턴스 종료
       kubectl -n kube-system scale deploy karpenter --replicas=0
       aws ec2 terminate-instances --region ap-northeast-2 --instance-ids <위 인스턴스 ID>
     (관리용 EC2 역할에는 EC2 종료 권한이 없음)
EOF
    exit 1
  fi
  echo "NodeClaim 0개"

  step "2. 컨트롤러 정지 (replicas 0)"
  kubectl -n "$NS" scale deploy "$DEPLOY" --replicas=0
  kubectl -n "$NS" wait --for=delete pod -l "$SELECTOR" --timeout=120s >/dev/null 2>&1 || true
  (( $(controller_pod_count) == 0 )) || fail "컨트롤러 Pod가 아직 남아 있습니다. 잠시 뒤 status로 확인하세요."

  step "3. 정지 직전에 생긴 Karpenter 노드가 없는지 다시 확인"
  if (( $(nodeclaim_count) > 0 )); then
    show_karpenter_nodes
    fail "정지 직전에 Karpenter 노드가 생겼습니다. 위 인스턴스를 로컬 AWS CLI로 종료한 뒤 stop-infra.sh를 실행하세요."
  fi
  echo "NodeClaim 0개 · 컨트롤러 정지 완료"

  step "다음: 로컬에서 stop-infra.sh 실행 (시작 후에는 karpenter-ctl.sh start)"
  ;;

start)
  step "1. 관리형 노드 Ready 확인 (기대 ${MANAGED_NODES}대)"
  kubectl get nodes -l eks.amazonaws.com/nodegroup -L topology.kubernetes.io/zone
  ready=$(kubectl get nodes -l eks.amazonaws.com/nodegroup --no-headers | awk '$2 == "Ready"' | wc -l)
  (( ready >= MANAGED_NODES )) ||
    fail "관리형 노드 Ready ${ready}/${MANAGED_NODES}대 - 모두 Ready가 된 뒤 다시 실행하세요."

  step "2. 컨트롤러 재개 (replicas ${REPLICAS})"
  kubectl -n "$NS" scale deploy "$DEPLOY" --replicas="$REPLICAS"
  if ! kubectl -n "$NS" rollout status deploy/"$DEPLOY" --timeout=180s; then
    kubectl -n "$NS" get pods -l "$SELECTOR" -o wide
    fail "컨트롤러가 Ready가 되지 않았습니다. Pending이면 AZ별 관리형 노드의 Pod 수 여유를 확인하세요. (컨트롤러 2개는 서로 다른 AZ의 관리형 노드에만 배치됨)"
  fi

  step "3. 상태"
  show_status
  ;;

status)
  show_status
  ;;

*)
  usage
  ;;
esac