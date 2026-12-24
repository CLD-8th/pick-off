locals {
  worker_names = toset(nonsensitive(keys(var.worker_tunnel_cidrs)))
}

# ALB 요청과 데이터 계층의 응답이 같은 허브를 경유하도록 설정한다.
resource "aws_route" "to_onprem" {
  for_each = var.route_table_ids

  route_table_id         = each.value
  destination_cidr_block = var.tunnel_cidr
  network_interface_id   = aws_instance.hub.primary_network_interface_id
}

resource "aws_vpc_security_group_egress_rule" "rds" {
  security_group_id            = aws_security_group.hub.id
  description                  = "Forward MySQL connections to RDS"
  referenced_security_group_id = var.db_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = 3306
  to_port                      = 3306

  tags = { Name = "${local.hub_name}-sg-rds-egress" }
}

resource "aws_vpc_security_group_egress_rule" "valkey" {
  security_group_id            = aws_security_group.hub.id
  description                  = "Forward connections to ElastiCache Valkey"
  referenced_security_group_id = var.cache_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = 6379
  to_port                      = 6379

  tags = { Name = "${local.hub_name}-sg-cache-egress" }
}

# 허브에서 송신 주소를 보존하므로 데이터 SG는 워커의 터널 주소를 허용한다.
resource "aws_vpc_security_group_ingress_rule" "rds_from_workers" {
  for_each = local.worker_names

  security_group_id = var.db_security_group_id
  description       = "MySQL from a WireGuard worker"
  cidr_ipv4         = var.worker_tunnel_cidrs[each.key]
  ip_protocol       = "tcp"
  from_port         = 3306
  to_port           = 3306

  tags = { Name = "${local.hub_name}-rds-from-onprem" }
}

resource "aws_vpc_security_group_ingress_rule" "valkey_from_workers" {
  for_each = local.worker_names

  security_group_id = var.cache_security_group_id
  description       = "Valkey from a WireGuard worker"
  cidr_ipv4         = var.worker_tunnel_cidrs[each.key]
  ip_protocol       = "tcp"
  from_port         = 6379
  to_port           = 6379

  tags = { Name = "${local.hub_name}-cache-from-onprem" }
}
