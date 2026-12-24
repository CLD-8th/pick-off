output "alert_topic_arn" {
  description = "운영 경보용 SNS Topic ARN"
  value       = module.alert.alert_topic_arn
}

output "emergency_topic_arn" {
  description = "비상 경보용 SNS Topic ARN"
  value       = module.alert.emergency_topic_arn
}

output "notification_lambda_arn" {
  description = "Slack 알림 전송 Lambda ARN"
  value       = module.alert.notification_lambda_arn
}

output "notification_lambda_function_name" {
  description = "Slack 알림 전송 Lambda 함수 이름"
  value       = module.alert.notification_lambda_function_name
}

output "alarm_names" {
  description = "운영 모니터링용 CloudWatch Alarm 이름 목록"
  value       = module.alert.alarm_names
}

output "dashboard_name" {
  description = "운영 모니터링용 CloudWatch 대시보드 이름"
  value       = module.cloudwatch_dashboard.dashboard_name
}
