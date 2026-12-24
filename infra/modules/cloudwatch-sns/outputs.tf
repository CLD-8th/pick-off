output "topic_arn" {
  description = "전환 Lambda가 구독할 SNS 토픽 ARN"
  value       = aws_sns_topic.switch.arn
}

output "slow_alarm_name" {
  description = "전환 Lambda가 상태를 조회할 온프레미스 지연 경보 이름"
  value       = aws_cloudwatch_metric_alarm.onprem_slow.alarm_name
}

output "down_alarm_name" {
  description = "전환 Lambda가 상태를 조회할 온프레미스 중단 경보 이름"
  value       = aws_cloudwatch_metric_alarm.onprem_down.alarm_name
}

output "slow_recovery_alarm_name" {
  description = "전환 Lambda가 상태를 조회할 온프레미스 지연 복귀 경보 이름"
  value       = aws_cloudwatch_metric_alarm.onprem_slow_recovery.alarm_name
}

output "down_recovery_alarm_name" {
  description = "전환 Lambda가 상태를 조회할 온프레미스 중단 복귀 경보 이름"
  value       = aws_cloudwatch_metric_alarm.onprem_down_recovery.alarm_name
}

output "alarm_arns" {
  description = "전환 Lambda에 조회를 허용할 온프레미스 전환·복귀 경보 ARN"
  value = [
    aws_cloudwatch_metric_alarm.onprem_slow.arn,
    aws_cloudwatch_metric_alarm.onprem_down.arn,
    aws_cloudwatch_metric_alarm.onprem_slow_recovery.arn,
    aws_cloudwatch_metric_alarm.onprem_down_recovery.arn,
  ]
}
