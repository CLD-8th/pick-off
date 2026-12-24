## main.tf
# Isolated 서브넷 NACL 설정

locals {
  # 인바운드 규칙
  # 100번대: Private 서브넷 / 터널 대역 -> Isolated 서브넷 (RDS / Cache 포트)
  # 200번대: Isolated 서브넷 -> Isolated 서브넷 (전체)

  # 아웃바운드 규칙
  # 100번대: Isolated 서브넷 -> Private 서브넷 / 터널 대역 (임시 포트)
  # 200번대: Isolated 서브넷 -> Isolated 서브넷 (전체)

  rules = concat(
    flatten([
      for ci, ck in keys(var.client_cidrs) : [
        for pi, pk in keys(var.ports) : {
          key         = "in-${pk}-from-${ck}"
          egress      = false
          rule_number = 100 + (ci * length(var.ports) + pi) * 10
          protocol    = "tcp"
          cidr        = var.client_cidrs[ck]
          from_port   = var.ports[pk]
          to_port     = var.ports[pk]
        }
      ]
    ]),
    [
      for i, k in keys(var.peer_cidrs) : {
        key         = "in-all-from-${k}"
        egress      = false
        rule_number = 200 + i * 10
        protocol    = "-1"
        cidr        = var.peer_cidrs[k]
        from_port   = 0
        to_port     = 0
      }
    ],
    [
      for i, k in keys(var.client_cidrs) : {
        key         = "out-ephemeral-to-${k}"
        egress      = true
        rule_number = 100 + i * 10
        protocol    = "tcp"
        cidr        = var.client_cidrs[k]
        from_port   = 1024
        to_port     = 65535
      }
    ],
    [
      for i, k in keys(var.peer_cidrs) : {
        key         = "out-all-to-${k}"
        egress      = true
        rule_number = 200 + i * 10
        protocol    = "-1"
        cidr        = var.peer_cidrs[k]
        from_port   = 0
        to_port     = 0
      }
    ],
  )
}

resource "aws_network_acl" "this" {
  vpc_id     = var.vpc_id
  subnet_ids = var.subnet_ids

  tags = { Name = "${var.team_name}-${var.environment}-isolated-nacl" }
}

resource "aws_network_acl_rule" "this" {
  for_each = { for r in local.rules : r.key => r }

  network_acl_id = aws_network_acl.this.id
  rule_number    = each.value.rule_number
  egress         = each.value.egress
  protocol       = each.value.protocol
  rule_action    = "allow"
  cidr_block     = each.value.cidr
  from_port      = each.value.from_port
  to_port        = each.value.to_port
}