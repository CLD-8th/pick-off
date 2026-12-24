locals {
  topic_name      = "${var.name_prefix}-switch"
  slow_alarm_name = "${var.name_prefix}-onprem-slow"
  down_alarm_name = "${var.name_prefix}-onprem-down"

  slow_recovery_alarm_name = "${var.name_prefix}-onprem-slow-recovery"
  down_recovery_alarm_name = "${var.name_prefix}-onprem-down-recovery"

  # 첫 경보 평가 전에 SNS 정책을 적용하도록 경보 이름으로 ARN을 계산한다.
  alarm_arn_prefix = format("arn:%s:cloudwatch:%s:%s:alarm", var.partition, var.region, var.account_id)

  dimensions = {
    LoadBalancer = var.load_balancer_arn_suffix
    TargetGroup  = var.onprem_target_group_arn_suffix
  }
}

resource "aws_sns_topic" "switch" {
  name = local.topic_name

  tags = { Name = local.topic_name }
}

resource "aws_sns_topic_policy" "switch" {
  arn = aws_sns_topic.switch.arn

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "AllowOnpremAlarmsToPublish"
      Effect    = "Allow"
      Principal = { Service = "cloudwatch.amazonaws.com" }
      Action    = "sns:Publish"
      Resource  = aws_sns_topic.switch.arn
      Condition = {
        ArnEquals = {
          "aws:SourceArn" = [
            "${local.alarm_arn_prefix}:${local.slow_alarm_name}",
            "${local.alarm_arn_prefix}:${local.down_alarm_name}",
            "${local.alarm_arn_prefix}:${local.slow_recovery_alarm_name}",
            "${local.alarm_arn_prefix}:${local.down_recovery_alarm_name}",
          ]
        }
        StringEquals = {
          "aws:SourceAccount" = var.account_id
        }
      }
    }]
  })
}

resource "aws_cloudwatch_metric_alarm" "onprem_slow" {
  alarm_name          = local.slow_alarm_name
  alarm_description   = "온프레미스 대상 그룹의 p95 응답 지연 감지"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "TargetResponseTime"
  extended_statistic  = "p95"
  comparison_operator = "GreaterThanThreshold"
  threshold           = var.slow_threshold_seconds
  period              = 60
  evaluation_periods  = 3
  datapoints_to_alarm = var.slow_datapoints_to_alarm
  treat_missing_data  = "missing"

  dimensions    = local.dimensions
  alarm_actions = [aws_sns_topic.switch.arn]

  tags = { Name = local.slow_alarm_name }

  depends_on = [aws_sns_topic_policy.switch]
}

resource "aws_cloudwatch_metric_alarm" "onprem_down" {
  alarm_name          = local.down_alarm_name
  alarm_description   = "온프레미스 대상 그룹의 정상 대상 수 부족 또는 지표 결측 감지"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HealthyHostCount"
  statistic           = "Minimum"
  comparison_operator = "LessThanThreshold"
  threshold           = 1
  period              = 60
  evaluation_periods  = 2
  datapoints_to_alarm = 2
  treat_missing_data  = "breaching"

  dimensions    = local.dimensions
  alarm_actions = [aws_sns_topic.switch.arn]

  tags = { Name = local.down_alarm_name }

  depends_on = [aws_sns_topic_policy.switch]
}

resource "aws_cloudwatch_metric_alarm" "onprem_slow_recovery" {
  alarm_name          = local.slow_recovery_alarm_name
  alarm_description   = "온프레미스 대상 그룹의 p95 응답 지연 복귀 조건 충족"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "TargetResponseTime"
  extended_statistic  = "p95"
  comparison_operator = "LessThanOrEqualToThreshold"
  threshold           = var.slow_recovery_threshold_seconds
  period              = 60
  evaluation_periods  = 10
  datapoints_to_alarm = var.slow_recovery_datapoints_to_alarm
  treat_missing_data  = "notBreaching"

  evaluation_window {
    wall_clock_window {
      timezone = "UTC"
    }
  }

  dimensions    = local.dimensions
  alarm_actions = [aws_sns_topic.switch.arn]

  tags = { Name = local.slow_recovery_alarm_name }

  depends_on = [aws_sns_topic_policy.switch]
}

resource "aws_cloudwatch_metric_alarm" "onprem_down_recovery" {
  alarm_name          = local.down_recovery_alarm_name
  alarm_description   = "온프레미스 대상 그룹의 정상 대상 수 복귀 조건 충족"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HealthyHostCount"
  statistic           = "Minimum"
  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1
  period              = 60
  evaluation_periods  = 5
  datapoints_to_alarm = 5
  treat_missing_data  = "notBreaching"

  evaluation_window {
    wall_clock_window {
      timezone = "UTC"
    }
  }

  dimensions    = local.dimensions
  alarm_actions = [aws_sns_topic.switch.arn]

  tags = { Name = local.down_recovery_alarm_name }

  depends_on = [aws_sns_topic_policy.switch]
}
