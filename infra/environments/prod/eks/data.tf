data "aws_caller_identity" "current" {}

# 앞선 루트의 outputs 를 읽음 — 루트 간 값 전달은 이 한 가지 방법만
data "terraform_remote_state" "network" {
  backend = "s3"

  config = {
    bucket = var.state_bucket
    key    = "prod/network/terraform.tfstate"
    region = var.region
  }
}

data "terraform_remote_state" "data" {
  backend = "s3"

  config = {
    bucket = var.state_bucket
    key    = "prod/data/terraform.tfstate"
    region = var.region
  }
}

data "terraform_remote_state" "foundation" {
  backend = "s3"

  config = {
    bucket = var.state_bucket
    key    = "prod/foundation/terraform.tfstate"
    region = var.region
  }
}

# 담당자가 계정에 만들어 둔 컨트롤러 공용 정책 — 이름으로 ARN 조회
data "aws_iam_policy" "alb_controller" {
  name = var.alb_controller_policy_name
}

locals {
  account_id   = data.aws_caller_identity.current.account_id
  name_prefix  = "${var.team_name}-${var.environment}"
  cluster_name = "${local.name_prefix}-eks"
  boundary_arn = "arn:aws:iam::${local.account_id}:policy/<permissions_boundary>"

  net        = data.terraform_remote_state.network.outputs
  db         = data.terraform_remote_state.data.outputs
  foundation = data.terraform_remote_state.foundation.outputs

  # 모듈 · 시작 템플릿에 넘길 태그 — provider default_tags 는 시작 템플릿의 tag_specifications 에 닿지 않음
  tags = {
    Owner       = var.owner
    Team        = var.team_number
    Environment = var.environment
    Project     = "pickoff"
    ManagedBy   = "terraform"
  }

  # 2개로 운영하는 시스템 Pod를 AZ별로 1개씩 배치 (필수)
  # 인프라 시작 시 먼저 Ready가 된 노드에 쌍이 함께 몰리는 문제 방지 - 두 번째 Pod는 다른 AZ 노드가 뜰 때까지 대기
  # matchLabelKeys: 롤링 업데이트 중 이전 버전 Pod를 빼고 같은 버전끼리만 분산 계산
  zone_spread = {
    for name, labels in {
      coredns        = { "k8s-app" = "kube-dns" }
      metrics_server = { "app.kubernetes.io/name" = "metrics-server" }
      ebs_csi        = { "app" = "ebs-csi-controller" }
    } :
    name => [{
      maxSkew           = 1
      topologyKey       = "topology.kubernetes.io/zone"
      whenUnsatisfiable = "DoNotSchedule"
      labelSelector     = { matchLabels = labels }
      matchLabelKeys    = ["pod-template-hash"]
    }]
  }
}
