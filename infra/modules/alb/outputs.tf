output "dns_name" {
  description = "Route 53 별칭에 연결할 ALB DNS 이름"
  value       = aws_lb.app.dns_name
}

output "zone_id" {
  description = "Route 53 별칭에 사용할 ALB 호스팅 영역 ID"
  value       = aws_lb.app.zone_id
}

output "security_group_id" {
  description = "TargetGroupBinding이 인바운드 출발지로 참조할 ALB 보안 그룹 ID"
  value       = aws_security_group.alb.id
}

output "eks_target_group_arn" {
  description = "TargetGroupBinding에 등록할 EKS IP 대상 그룹 ARN"
  value       = aws_lb_target_group.app["eks"].arn
}

output "onprem_target_group_arn" {
  description = "전환 Lambda에 전달할 온프레미스 대상 그룹 ARN"
  value       = aws_lb_target_group.app["onprem"].arn
}

output "listener_rule_arn" {
  description = "전환 Lambda가 가중치를 변경할 HTTPS 리스너 규칙 ARN"
  value       = aws_lb_listener_rule.app.arn
}

output "load_balancer_arn_suffix" {
  description = "CloudWatch LoadBalancer 차원에 사용할 ALB ARN 접미사"
  value       = aws_lb.app.arn_suffix
}

output "onprem_target_group_arn_suffix" {
  description = "CloudWatch TargetGroup 차원에 사용할 온프레미스 대상 그룹 ARN 접미사"
  value       = aws_lb_target_group.app["onprem"].arn_suffix
}

output "eks_target_group_arn_suffix" {
  description = "CloudWatch TargetGroup 차원에 사용할 EKS 대상 그룹 ARN 접미사"
  value       = aws_lb_target_group.app["eks"].arn_suffix
}