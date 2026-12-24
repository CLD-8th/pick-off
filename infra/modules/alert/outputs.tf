output "alert_topic_arn" {
  description = "운영 경보용 SNS Topic ARN"
  value       = aws_sns_topic.alert.arn
}

output "emergency_topic_arn" {
  description = "비상 경보용 SNS Topic ARN"
  value       = aws_sns_topic.emergency.arn
}

output "notification_lambda_arn" {
  description = "Slack 알림 전송 Lambda ARN"
  value       = aws_lambda_function.alert.arn
}

output "notification_lambda_function_name" {
  description = "Slack 알림 전송 Lambda 함수 이름"
  value       = aws_lambda_function.alert.function_name
}

output "alarm_names" {
  description = "운영 모니터링용 CloudWatch Alarm 이름 목록"

  value = [
    aws_cloudwatch_metric_alarm.eks_unhealthy.alarm_name,
    aws_cloudwatch_metric_alarm.target_5xx["onprem"].alarm_name,
    aws_cloudwatch_metric_alarm.target_5xx["eks"].alarm_name,
    aws_cloudwatch_metric_alarm.elb_5xx.alarm_name,
    aws_cloudwatch_metric_alarm.weight_lambda_errors.alarm_name,
    aws_cloudwatch_metric_alarm.weight_lambda_throttles.alarm_name,
    aws_cloudwatch_metric_alarm.rds_free_storage.alarm_name,
    aws_cloudwatch_metric_alarm.notification_errors.alarm_name
  ]
}