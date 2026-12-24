#!/usr/bin/env bash
set -euo pipefail

fail() {
  printf '오류: %s\n' "$*" >&2
  exit 1
}

case "${1:-}" in
  -h|--help)
    printf '레포 루트에서 실행: ./script/stop-infra.sh\n'
    printf 'EKS 0대 요청 → NAT 비활성화 → RDS와 관리용·허브 EC2 중지\n'
    exit 0
    ;;
esac
(( $# == 0 )) || fail '사용법은 ./script/stop-infra.sh --help로 확인하세요.'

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

printf '1. EKS 노드 0대 요청\n'
cluster=$(tf eks output -raw cluster_name)
node_group=$(aws_infra eks list-nodegroups --cluster-name "$cluster" --query nodegroups --output json \
  | jq -er 'if length == 1 then .[0] else error("관리형 노드 그룹을 확인하세요.") end')
scaling=$(aws_infra eks describe-nodegroup --cluster-name "$cluster" --nodegroup-name "$node_group" \
  --query 'nodegroup.scalingConfig' --output json)
if ! jq -e '.minSize == 0 and .maxSize == 4 and .desiredSize == 0' <<<"$scaling" >/dev/null; then
  aws_infra eks update-nodegroup-config --cluster-name "$cluster" --nodegroup-name "$node_group" \
    --scaling-config minSize=0,maxSize=4,desiredSize=0 --query 'update.status' --output text
fi

printf '2. NAT 비활성화\n'
tf network apply -var=enable_nat=false

printf '3. RDS와 관리용·허브 EC2 중지\n'
db=$(tf data output -raw rds_identifier)
db_status=$(aws_infra rds describe-db-instances --db-instance-identifier "$db" \
  --query 'DBInstances[0].DBInstanceStatus' --output text)
case "$db_status" in
  available)
    aws_infra rds stop-db-instance --db-instance-identifier "$db" \
      --query 'DBInstance.DBInstanceStatus' --output text
    ;;
  stopping|stopped) printf 'RDS 상태 %s\n' "$db_status" ;;
  *) fail "RDS 상태를 확인하세요 ($db_status)." ;;
esac

admin_id=$(tf eks output -raw admin_instance_id)
hub_id=$(tf hybrid output -raw hub_instance_id)
for instance_id in "$admin_id" "$hub_id"; do
  status=$(aws_infra ec2 describe-instances --instance-ids "$instance_id" \
    --query 'Reservations[0].Instances[0].State.Name' --output text)
  case "$status" in
    running)
      aws_infra ec2 stop-instances --instance-ids "$instance_id" \
        --query 'StoppingInstances[0].CurrentState.Name' --output text
      ;;
    stopping|stopped) printf '%s 상태 %s\n' "$instance_id" "$status" ;;
    *) fail "$instance_id 상태를 확인하세요 ($status)." ;;
  esac
done
