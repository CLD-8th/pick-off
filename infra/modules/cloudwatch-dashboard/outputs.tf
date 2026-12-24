output "dashboard_name" {
  description = "운영 모니터링용 CloudWatch 대시보드 이름"
  value       = aws_cloudwatch_dashboard.main.dashboard_name
}
