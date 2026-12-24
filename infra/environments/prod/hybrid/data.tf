data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

data "aws_secretsmanager_secret" "slack_deploy" {
  name = "team02/prod/slack-webhook-deploy"
}

data "terraform_remote_state" "network" {
  backend = "s3"

  config = {
    bucket = local.state_bucket
    key    = "prod/network/terraform.tfstate"
    region = local.region
  }
}

data "terraform_remote_state" "foundation" {
  backend = "s3"

  config = {
    bucket = local.state_bucket
    key    = "prod/foundation/terraform.tfstate"
    region = local.region
  }
}

data "terraform_remote_state" "eks" {
  backend = "s3"

  config = {
    bucket = local.state_bucket
    key    = "prod/eks/terraform.tfstate"
    region = local.region
  }
}

locals {
  region       = "ap-northeast-2"
  account_id   = data.aws_caller_identity.current.account_id
  partition    = data.aws_partition.current.partition
  name_prefix  = "team02-prod"
  state_bucket = "<tfstate_bucket>"
  network      = data.terraform_remote_state.network.outputs

  permissions_boundary_arn = "arn:${local.partition}:iam::${local.account_id}:policy/<permissions_boundary>"
}

# network가 넘긴 퍼블릭 서브넷 후보에서 2a를 선택한다.
data "aws_subnet" "hub" {
  vpc_id            = local.network.vpc_id
  availability_zone = "ap-northeast-2a"

  filter {
    name   = "subnet-id"
    values = local.network.public_subnet_ids
  }
}
