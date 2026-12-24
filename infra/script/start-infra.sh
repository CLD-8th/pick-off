#!/usr/bin/env bash
set -euo pipefail

usage() {
  printf '레포 루트에서 실행: ./script/start-infra.sh (EKS 목표 노드 4대)\n'
}

fail() {
  printf '오류: %s\n' "$*" >&2
  exit 1
}

case "${1:-}" in
  -h|--help) usage; exit 0 ;;
esac

(( $# == 0 )) || fail '사용법은 ./script/start-infra.sh --help로 확인하세요.'
readonly day_nodes=4

prod_dir=environments/prod
[[ -f "$prod_dir/network/backend.tf" ]] || fail '인프라 레포 루트에서 실행하세요.'

tf() {
  local root="$prod_dir/$1"
  shift
  if [[ ! -f "$root/.terraform/terraform.tfstate" ]]; then
    terraform -chdir="$root" init -input=false -lockfile=readonly >&2 || return
  fi
  terraform -chdir="$root" "$@"
}

region=$(tf network output -json azs | jq -er '.[0][:-1]')
aws_infra() {
  aws --region "$region" --no-cli-pager "$@"
}

printf '1. RDS 시작\n'
db=$(tf data output -raw rds_identifier)
db_status=$(aws_infra rds describe-db-instances --db-instance-identifier "$db" \
  --query 'DBInstances[0].DBInstanceStatus' --output text)
case "$db_status" in
  stopped)
    aws_infra rds start-db-instance --db-instance-identifier "$db" \
      --query 'DBInstance.DBInstanceStatus' --output text
    ;;
  starting|available) printf 'RDS 상태 %s\n' "$db_status" ;;
  *) fail "RDS 상태를 확인하세요 ($db_status)." ;;
esac

printf '2. NAT 생성\n'
tf network apply -var=enable_nat=true

printf '3. EKS 노드 %s대 요청\n' "$day_nodes"
cluster=$(tf eks output -raw cluster_name)
node_group=$(aws_infra eks list-nodegroups --cluster-name "$cluster" --query nodegroups --output json \
  | jq -er 'if length == 1 then .[0] else error("관리형 노드 그룹을 확인하세요.") end')
scaling=$(aws_infra eks describe-nodegroup --cluster-name "$cluster" --nodegroup-name "$node_group" \
  --query 'nodegroup.scalingConfig' --output json)
if ! jq -e --argjson desired "$day_nodes" \
    '.minSize == 0 and .maxSize == 4 and .desiredSize == $desired' <<<"$scaling" >/dev/null; then
  aws_infra eks update-nodegroup-config --cluster-name "$cluster" --nodegroup-name "$node_group" \
    --scaling-config "minSize=0,maxSize=4,desiredSize=$day_nodes" --query 'update.status' --output text
fi

printf '4. 관리용 EC2와 허브 EC2 시작\n'
admin_id=$(tf eks output -raw admin_instance_id)
hub_id=$(tf hybrid output -raw hub_instance_id)
for instance_id in "$admin_id" "$hub_id"; do
  status=$(aws_infra ec2 describe-instances --instance-ids "$instance_id" \
    --query 'Reservations[0].Instances[0].State.Name' --output text)
  case "$status" in
    stopped)
      aws_infra ec2 start-instances --instance-ids "$instance_id" \
        --query 'StartingInstances[0].CurrentState.Name' --output text
      ;;
    pending|running) printf '%s 상태 %s\n' "$instance_id" "$status" ;;
    *) fail "$instance_id 상태를 확인하세요 ($status)." ;;
  esac
done
