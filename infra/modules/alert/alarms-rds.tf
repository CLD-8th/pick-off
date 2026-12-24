# ==================================================
# CloudWatch Alarm - RDS FreeStorageSpace
# ==================================================

resource "aws_cloudwatch_metric_alarm" "rds_free_storage" {
  alarm_name        = "${var.name_prefix}-alert-rds-free-storage"
  alarm_description = "RDS 남은 스토리지 공간 4 GiB 미만"

  namespace   = "AWS/RDS"
  metric_name = "FreeStorageSpace"
  statistic   = "Minimum"

  comparison_operator = "LessThanThreshold"
  threshold           = 4 * 1024 * 1024 * 1024 # K-> M -> G

  period              = 300
  evaluation_periods  = 3
  datapoints_to_alarm = 3

  treat_missing_data = "missing"

  dimensions = {
    DBInstanceIdentifier = var.rds_identifier
  }

  alarm_actions = [aws_sns_topic.alert.arn]
  ok_actions    = [aws_sns_topic.alert.arn]

  tags = {
    Name  = "${var.name_prefix}-alert-rds-free-storage"
    Owner = var.owner
  }

  depends_on = [aws_sns_topic_policy.alert]
}
