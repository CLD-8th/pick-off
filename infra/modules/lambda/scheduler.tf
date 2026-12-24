resource "aws_scheduler_schedule_group" "switch" {
  name = local.function_name

  tags = { Name = local.function_name }
}

# 같은 ALARM 상태가 이어져도 최신 지표와 만료된 예약을 다시 확인한다.
resource "aws_scheduler_schedule" "reconcile" {
  name                = "${local.function_name}-reconcile"
  group_name          = aws_scheduler_schedule_group.switch.name
  schedule_expression = "rate(1 minute)"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = aws_lambda_function.switch.arn
    role_arn = aws_iam_role.scheduler.arn
    input    = jsonencode({ type = "reconcile" })
  }

  depends_on = [aws_iam_role_policy.scheduler]
}
