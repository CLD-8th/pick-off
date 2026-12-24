## main.tf
# Network / Security / NACL 모듈 호출

data "aws_availability_zones" "available" {
  state = "available"
}

locals {
  cluster_name = "${var.team_name}-${var.environment}-eks"

  # 리전의 가용 영역 중 앞 두 개 — 서울은 2a · 2c 를 씀 (2b 는 대부분 인스턴스 유형이 없음)
  azs = [for az in data.aws_availability_zones.available.names : az if endswith(az, "a") || endswith(az, "c")]
}

module "network" {
  source = "../../../modules/network"

  team_name    = var.team_name
  environment  = var.environment
  vpc_cidr     = var.vpc_cidr
  azs          = local.azs
  enable_nat   = var.enable_nat
  single_nat   = var.single_nat
  cluster_name = local.cluster_name
}

module "security" {
  source = "../../../modules/security"

  team_name   = var.team_name
  environment = var.environment
  vpc_id      = module.network.vpc_id
}

# 격리 서브넷(RDS · Valkey) NACL — 보안 그룹과 별개로 서브넷 단위에서 한 번 더 막음
module "isolated_nacl" {
  source = "../../../modules/nacl"

  team_name   = var.team_name
  environment = var.environment
  vpc_id      = module.network.vpc_id
  subnet_ids  = module.network.isolated_subnet_ids

  # Private 서브넷 대역 + 온프레미스 터널 대역
  client_cidrs = merge(module.network.private_subnet_cidrs, var.onprem_cidrs)
  # Isolated 서브넷 대역
  peer_cidrs = module.network.isolated_subnet_cidrs
}