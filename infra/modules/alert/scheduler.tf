# ==================================================
# EventBridge Scheduler Group
# ==================================================

resource "aws_scheduler_schedule_group" "alert" {
  name = "${var.name_prefix}-alert"

  tags = {
    Name  = "${var.name_prefix}-alert"
    Owner = var.owner
  }
}

# ==================================================
# EventBridge Scheduler - Heartbeat
# ==================================================

resource "aws_scheduler_schedule" "heartbeat" {
  name       = "${var.name_prefix}-alert-heartbeat"
  group_name = aws_scheduler_schedule_group.alert.name

  description         = "운영 알림 시스템 30분 주기 정상 동작 확인"
  schedule_expression = "rate(30 minutes)"
  state               = "ENABLED"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = aws_sns_topic.alert.arn
    role_arn = aws_iam_role.scheduler.arn

    input = jsonencode({
      type = "heartbeat"
    })

    retry_policy {
      maximum_event_age_in_seconds = 300
      maximum_retry_attempts       = 2
    }
  }

  depends_on = [
    aws_iam_role_policy.scheduler,
    aws_sns_topic_subscription.alert
  ]
}