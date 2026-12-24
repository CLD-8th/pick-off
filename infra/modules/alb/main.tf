resource "aws_lb" "app" {
  name               = "${var.name_prefix}-alb"
  internal           = false
  load_balancer_type = "application"
  ip_address_type    = "ipv4"
  subnets            = var.public_subnet_ids
  security_groups    = [aws_security_group.alb.id]

  tags = { Name = "${var.name_prefix}-alb" }
}

resource "aws_lb_listener" "http_readiness" {
  load_balancer_arn = aws_lb.app.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type = "fixed-response"

    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
}

# Route 53은 ALB 고유 도메인에서 각 대상 그룹을 개별적으로 점검한다.
resource "aws_lb_listener_rule" "http_readiness" {
  for_each = aws_lb_target_group.app

  listener_arn = aws_lb_listener.http_readiness.arn
  priority     = each.key == "onprem" ? 10 : 20

  action {
    type             = "forward"
    target_group_arn = each.value.arn
  }

  condition {
    host_header {
      values = [aws_lb.app.dns_name]
    }
  }

  condition {
    http_request_method {
      values = ["GET"]
    }
  }

  condition {
    path_pattern {
      values = [local.readiness_path]
    }
  }

  condition {
    query_string {
      key   = "target"
      value = each.key
    }
  }
}

resource "aws_lb_listener" "https" {
  load_balancer_arn = aws_lb.app.arn
  port              = 443
  protocol          = "HTTPS"
  certificate_arn   = var.certificate_arn
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"

  default_action {
    type = "fixed-response"

    fixed_response {
      content_type = "text/plain"
      status_code  = "404"
    }
  }
}

resource "aws_lb_listener_rule" "big_match" {
  listener_arn = aws_lb_listener.https.arn
  priority     = 50

  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.app["eks"].arn
  }

  condition {
    host_header {
      values = [var.service_hostname]
    }
  }
  condition {
    http_request_method {
      values = ["PUT"]
    }
  }
  condition {
    path_pattern {
      values = ["/api/v1/ops/fixtures/*/big-match"]
    }
  }
}

resource "aws_lb_listener_rule" "app" {
  listener_arn = aws_lb_listener.https.arn
  priority     = 100

  action {
    type = "forward"

    forward {
      target_group {
        arn    = aws_lb_target_group.app["onprem"].arn
        weight = 70
      }

      target_group {
        arn    = aws_lb_target_group.app["eks"].arn
        weight = 30
      }
    }
  }

  condition {
    host_header {
      values = [var.service_hostname]
    }
  }

  lifecycle {
    # 대상 그룹은 집합이므로 Lambda가 변경하는 가중치는 집합 단위로 보존한다.
    ignore_changes = [action[0].forward[0].target_group]

    # 대상 그룹 ARN이 교체되면 새 ARN으로 규칙을 다시 연결한다.
    replace_triggered_by = [
      aws_lb_target_group.app["onprem"].arn,
      aws_lb_target_group.app["eks"].arn,
    ]
  }
}
