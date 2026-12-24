resource "aws_security_group" "alb" {
  name        = "${var.name_prefix}-alb-sg"
  description = "Public application load balancer"
  vpc_id      = var.vpc_id

  tags = { Name = "${var.name_prefix}-alb-sg" }
}

resource "aws_vpc_security_group_ingress_rule" "http_readiness" {
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 80
  to_port           = 80
}

resource "aws_vpc_security_group_ingress_rule" "https" {
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}

resource "aws_vpc_security_group_egress_rule" "onprem" {
  for_each = local.worker_names

  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = var.worker_tunnel_cidrs[each.key]
  ip_protocol       = "tcp"
  from_port         = local.target_ports.onprem
  to_port           = local.target_ports.onprem
}

resource "aws_vpc_security_group_egress_rule" "eks" {
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = var.vpc_cidr
  ip_protocol       = "tcp"
  from_port         = local.target_ports.eks
  to_port           = local.target_ports.eks
}

resource "aws_vpc_security_group_ingress_rule" "hub_from_alb" {
  security_group_id            = var.hub_security_group_id
  referenced_security_group_id = aws_security_group.alb.id
  ip_protocol                  = "tcp"
  from_port                    = local.target_ports.onprem
  to_port                      = local.target_ports.onprem
}
