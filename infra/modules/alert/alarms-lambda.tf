# ==================================================
# CloudWatch Alarm - Weight Lambda Errors
# ==================================================

resource "aws_cloudwatch_metric_alarm" "weight_lambda_errors" {
  alarm_name        = "${var.name_prefix}-alert-weight-lambda-errors"
  alarm_description = "가중치 변경 Lambda 실행 오류 발생"

  namespace   = "AWS/Lambda"
  metric_name = "Errors" # Lambda 실행 실패 횟수를 나타내는 지표를 선택
  statistic   = "Sum"    # 해당 평가 구간에 수집된 Errors 값들을 합산

  comparison_operator = "GreaterThanOrEqualToThreshold" # >=
  threshold           = 1

  period              = 60
  evaluation_periods  = 1
  datapoints_to_alarm = 1

  treat_missing_data = "notBreaching"

  dimensions = {
    FunctionName = var.switch_lambda_function_name
  }

  alarm_actions = [aws_sns_topic.alert.arn]
  ok_actions    = [aws_sns_topic.alert.arn]

  tags = {
    Name  = "${var.name_prefix}-alert-weight-lambda-errors"
    Owner = var.owner
  }

  depends_on = [aws_sns_topic_policy.alert]
}

# ==================================================
# CloudWatch Alarm - Weight Lambda Throttles
# ==================================================

# Throttles는 단순히 한 번 발생했을 때보다는 반복적으로 발생했을 때 경보를 전달

resource "aws_cloudwatch_metric_alarm" "weight_lambda_throttles" {
  alarm_name        = "${var.name_prefix}-alert-weight-lambda-throttles"
  alarm_description = "가중치 변경 Lambda 호출 제한 반복 발생"

  namespace   = "AWS/Lambda"
  metric_name = "Throttles" # Throttles 인식하는 부분
  statistic   = "Sum"

  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1

  period              = 60
  evaluation_periods  = 3
  datapoints_to_alarm = 2

  treat_missing_data = "notBreaching"

  dimensions = {
    FunctionName = var.switch_lambda_function_name
  }

  alarm_actions = [aws_sns_topic.alert.arn]
  ok_actions    = [aws_sns_topic.alert.arn]

  tags = {
    Name  = "${var.name_prefix}-alert-weight-lambda-throttles"
    Owner = var.owner
  }

  depends_on = [aws_sns_topic_policy.alert]
}

# ==================================================
# CloudWatch Alarm - Notification Lambda Errors
# ==================================================

resource "aws_cloudwatch_metric_alarm" "notification_errors" {
  alarm_name        = "${var.name_prefix}-alert-notification-errors"
  alarm_description = "Slack 알림 전송 Lambda 실행 오류 발생"

  namespace   = "AWS/Lambda"
  metric_name = "Errors"
  statistic   = "Sum"

  comparison_operator = "GreaterThanOrEqualToThreshold"
  threshold           = 1

  period              = 60
  evaluation_periods  = 1
  datapoints_to_alarm = 1

  treat_missing_data = "notBreaching"

  dimensions = {
    FunctionName = aws_lambda_function.alert.function_name
  }

  alarm_actions = [aws_sns_topic.emergency.arn]
  ok_actions    = [aws_sns_topic.emergency.arn]

  tags = {
    Name  = "${var.name_prefix}-alert-notification-errors"
    Owner = var.owner
  }

  depends_on = [aws_sns_topic_policy.emergency]
}
