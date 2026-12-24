## main.tf
# VPC, 서브넷(Public / Private / Isolated)
# IGW, NAT, 라우팅 테이블

locals {
  subnets = merge(
    { for i, az in var.azs : "public-${substr(az, -1, 1)}" => {
      az = az, tier = "public", index = 0 + i
    } },
    { for i, az in var.azs : "private-${substr(az, -1, 1)}" => {
      az = az, tier = "private", index = 10 + i
    } },
    { for i, az in var.azs : "isolated-${substr(az, -1, 1)}" => {
      az = az, tier = "isolated", index = 20 + i
    } },
  )

  # 계층별 EKS 역할 태그 — 퍼블릭은 인터넷용 LB · 프라이빗은 내부용 LB · 격리는 없음
  # Private -> Karpenter가 노드를 만들 서브넷을 찾는 태그 추가 (EC2NodeClass의 subnetSelectorTerms)
  tier_tags = {
    public = { "kubernetes.io/role/elb" = "1" }
    private = {
      "kubernetes.io/role/internal-elb" = "1"
      "karpenter.sh/discovery"          = var.cluster_name
    }
    isolated = {}
  }

  # AZ 끝 글자(a · c) → 번호(0 · 1) — NAT · 라우팅 테이블의 짝을 찾는 데 씀
  az_index = { for i, az in var.azs : substr(az, -1, 1) => i }

  nat_count = var.enable_nat ? (var.single_nat ? 1 : length(var.azs)) : 0
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = { Name = "${var.team_name}-${var.environment}-vpc" }
}

resource "aws_subnet" "this" {
  for_each = local.subnets

  vpc_id                  = aws_vpc.this.id
  availability_zone       = each.value.az
  cidr_block              = cidrsubnet(var.vpc_cidr, 8, each.value.index)
  map_public_ip_on_launch = false

  tags = merge(
    { Name = "${var.team_name}-${var.environment}-${each.key}", Tier = each.value.tier },
    local.tier_tags[each.value.tier],
    { "kubernetes.io/cluster/${var.cluster_name}" = "shared" }
  )
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.team_name}-${var.environment}-igw" }
}

resource "aws_eip" "nat" {
  count  = local.nat_count
  domain = "vpc"
  tags   = { Name = "${var.team_name}-${var.environment}-nat-eip-${count.index + 1}" }
}

resource "aws_nat_gateway" "this" {
  count = local.nat_count

  allocation_id = aws_eip.nat[count.index].id
  subnet_id     = aws_subnet.this["public-${substr(var.azs[count.index], -1, 1)}"].id
  tags          = { Name = "${var.team_name}-${var.environment}-nat-${count.index + 1}" }

  depends_on = [aws_internet_gateway.this]
}

# 퍼블릭 라우팅 테이블 하나 — 0.0.0.0/0 → IGW
resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.team_name}-${var.environment}-public-rt" }
}

resource "aws_route" "public_internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.this.id
}

# 프라이빗 라우팅 테이블은 AZ 마다 하나 — NAT 가 둘일 때 각자 자기 AZ 의 NAT 로
resource "aws_route_table" "private" {
  for_each = { for az in var.azs : substr(az, -1, 1) => az }

  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.team_name}-${var.environment}-private-${each.key}-rt" }
}

resource "aws_route" "private_nat" {
  # enable_nat 가 false 면 빈 맵 → 경로 0개 (프라이빗 서브넷이 밖으로 못 나감)
  for_each = { for k, rt in aws_route_table.private : k => rt if var.enable_nat }

  route_table_id         = each.value.id
  destination_cidr_block = "0.0.0.0/0"
  nat_gateway_id         = aws_nat_gateway.this[var.single_nat ? 0 : local.az_index[each.key]].id
}

# 격리 라우팅 테이블 — local 경로만 (0.0.0.0/0 없음)
resource "aws_route_table" "isolated" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.team_name}-${var.environment}-isolated-rt" }
}

resource "aws_route_table_association" "this" {
  for_each = local.subnets

  subnet_id = aws_subnet.this[each.key].id
  route_table_id = (
    each.value.tier == "public" ? aws_route_table.public.id :
    each.value.tier == "private" ? aws_route_table.private[substr(each.value.az, -1, 1)].id :
    aws_route_table.isolated.id
  )
}