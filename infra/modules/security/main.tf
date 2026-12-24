## main.tf
# 보안 그룹 - 관리용 EC2 / DB / Cache
# 보안 그룹 인바운드 규칙 - 관리용 EC2 -> DB / Cache
# 보안 그룹 아웃바운드 규칙 - 모두 허용

locals {
  # SG 세 개를 목록으로 — dynamic 블록이 아니라 for_each 로 SG 자체를 만듦
  groups = {
    admin = { description = "Admin EC2 - no inbound (Session Manager)" }
    db    = { description = "RDS MySQL - from admin SG and cluster SG" }
    cache = { description = "ElastiCache Valkey - from admin SG and cluster SG" }
  }

  # (대상 SG · 포트 · 소스 SG) 규칙 목록 — 클러스터 SG 규칙은 EKS 루트가 추가(같은 모양)
  rules = concat(
    [
      { key = "db-from-admin", sg = "db", port = var.db_port, source = "admin" },
      { key = "cache-from-admin", sg = "cache", port = var.cache_port, source = "admin" },
    ]
  )
}

resource "aws_security_group" "this" {
  for_each = local.groups

  name        = "${var.team_name}-${var.environment}-${each.key}-sg"
  description = each.value.description
  vpc_id      = var.vpc_id

  tags = { Name = "${var.team_name}-${var.environment}-${each.key}-sg" }
}

# 인바운드 — 소스가 SG 인 규칙 (CIDR 없음)
resource "aws_vpc_security_group_ingress_rule" "from_sg" {
  for_each = { for r in local.rules : r.key => r }

  security_group_id            = aws_security_group.this[each.value.sg].id
  referenced_security_group_id = aws_security_group.this[each.value.source].id
  from_port                    = each.value.port
  to_port                      = each.value.port
  ip_protocol                  = "tcp"
  description                  = "from ${each.value.source}-sg"

  tags = { Name = "${var.team_name}-${var.environment}-${each.key}" }
}

# 아웃바운드 — 세 SG 모두 전부 허용 (콘솔 기본값과 같음)
resource "aws_vpc_security_group_egress_rule" "all" {
  for_each = aws_security_group.this

  security_group_id = each.value.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
  description       = "all outbound"
}