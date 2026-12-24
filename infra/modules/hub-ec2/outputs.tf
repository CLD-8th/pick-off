output "instance_id" {
  description = "Session Manager 접속에 사용할 허브 EC2 인스턴스 ID"
  value       = aws_instance.hub.id
}

output "hub_security_group_id" {
  description = "alb 모듈이 트래픽 허용 규칙을 추가할 허브 보안 그룹 ID"
  value       = aws_security_group.hub.id
}
