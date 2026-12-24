locals {
  target_ports = {
    onprem = 30080
    eks    = 8080
  }

  readiness_path = "/readyz"

  worker_names = toset(nonsensitive(keys(var.worker_tunnel_cidrs)))
}

resource "aws_lb_target_group" "app" {
  for_each = local.target_ports

  name        = "${var.name_prefix}-tg-${each.key}"
  vpc_id      = var.vpc_id
  target_type = "ip"
  protocol    = "HTTP"
  port        = each.value

  health_check {
    protocol            = "HTTP"
    port                = "traffic-port"
    path                = local.readiness_path
    matcher             = "200"
    interval            = 15
    healthy_threshold   = 2
    unhealthy_threshold = 2
  }

  tags = {
    Name   = "${var.name_prefix}-tg-${each.key}"
    Target = each.key
  }
}

# EKS Pod IP는 클러스터의 TargetGroupBinding이 등록한다.
resource "aws_lb_target_group_attachment" "onprem" {
  for_each = local.worker_names

  target_group_arn  = aws_lb_target_group.app["onprem"].arn
  target_id         = cidrhost(var.worker_tunnel_cidrs[each.key], 0)
  port              = local.target_ports.onprem
  availability_zone = "all"
}
