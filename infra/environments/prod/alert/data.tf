data "aws_caller_identity" "current" {}

data "aws_partition" "current" {}

# ==================================================
# Foundation Remote State
# ==================================================

data "terraform_remote_state" "foundation" {
  backend = "s3"

  config = {
    bucket = local.state_bucket
    key    = "prod/foundation/terraform.tfstate"
    region = local.region
  }
}

# ==================================================
# Hybrid Remote State
# ==================================================

data "terraform_remote_state" "hybrid" {
  backend = "s3"

  config = {
    bucket = local.state_bucket
    key    = "prod/hybrid/terraform.tfstate"
    region = local.region
  }
}

# ==================================================
# Data Remote State
# ==================================================

data "terraform_remote_state" "data" {
  backend = "s3"

  config = {
    bucket = local.state_bucket
    key    = "prod/data/terraform.tfstate"
    region = local.region
  }
}

# 기존 Valkey 복제 그룹에서 CloudWatch 지표를 표시할 멤버를 조회한다.
data "aws_elasticache_replication_group" "valkey" {
  replication_group_id = "${local.name_prefix}-valkey"
}

# ==================================================
# Common Local Values
# ==================================================

locals {
  region       = "ap-northeast-2"
  account_id   = data.aws_caller_identity.current.account_id
  partition    = data.aws_partition.current.partition
  name_prefix  = "team02-prod"
  state_bucket = "<tfstate_bucket>"

  foundation = data.terraform_remote_state.foundation.outputs
  hybrid     = data.terraform_remote_state.hybrid.outputs
  database   = data.terraform_remote_state.data.outputs

  permissions_boundary_arn = "arn:${local.partition}:iam::${local.account_id}:policy/<permissions_boundary>"
}