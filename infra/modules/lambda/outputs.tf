output "switch_lambda_arn" {
  description = "EventBridge Scheduler가 호출할 전환 Lambda ARN"
  value       = aws_lambda_function.switch.arn
}

output "scheduler_role_arn" {
  description = "전환 Lambda 호출을 허용하는 Scheduler 역할 ARN"
  value       = aws_iam_role.scheduler.arn
}

output "scheduler_schedule_group_name" {
  description = "빅매치 시작·종료 일정을 등록할 Scheduler 그룹 이름"
  value       = aws_scheduler_schedule_group.switch.name
}

output "switch_state_table_name" {
  description = "빅매치 예약과 ALB 전환 상태를 보관하는 기존 DynamoDB 테이블 이름"
  value       = aws_dynamodb_table.switch.name
}

output "switch_state_table_arn" {
  description = "EKS 앱의 예약 항목 권한 설정에 사용할 DynamoDB 테이블 ARN"
  value       = aws_dynamodb_table.switch.arn
}
