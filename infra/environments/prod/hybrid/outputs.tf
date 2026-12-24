output "hub_instance_id" {
  description = "Session Manager로 접속할 WireGuard 허브 인스턴스 ID"
  value       = module.hub_ec2.instance_id
}

output "hub_security_group_id" {
  description = "WireGuard 허브 EC2의 보안 그룹 ID"
  value       = module.hub_ec2.hub_security_group_id
}

output "alb_dns_name" {
  description = "Route 53 별칭에 연결할 ALB DNS 이름"
  value       = module.alb.dns_name
}

output "alb_zone_id" {
  description = "Route 53 별칭에 사용할 ALB 호스팅 영역 ID"
  value       = module.alb.zone_id
}

output "alb_sg_id" {
  description = "EKS TargetGroupBinding에 전달할 ALB 보안 그룹 ID"
  value       = module.alb.security_group_id
}

output "tg_eks_arn" {
  description = "EKS TargetGroupBinding에 전달할 IP 대상 그룹 ARN"
  value       = module.alb.eks_target_group_arn
}

output "switch_lambda_arn" {
  description = "빅매치 시작·종료 일정의 EventBridge Scheduler 대상 ARN"
  value       = module.alb_weight_lambda.switch_lambda_arn
}

output "scheduler_role_arn" {
  description = "EventBridge Scheduler가 전환 Lambda를 호출할 때 사용할 실행 역할 ARN"
  value       = module.alb_weight_lambda.scheduler_role_arn
}

output "scheduler_schedule_group_name" {
  description = "빅매치 시작·종료 일정을 등록할 EventBridge Scheduler 그룹"
  value       = module.alb_weight_lambda.scheduler_schedule_group_name
}

output "switch_state_table_name" {
  description = "EKS 앱의 BIG_MATCH_ROUTING_TABLE 값"
  value       = module.alb_weight_lambda.switch_state_table_name
}

output "switch_state_table_arn" {
  value = module.alb_weight_lambda.switch_state_table_arn
}

output "load_balancer_arn_suffix" {
  description = "운영 경보에서 사용할 ALB ARN 접미사"
  value       = module.alb.load_balancer_arn_suffix
}

output "onprem_target_group_arn_suffix" {
  description = "운영 경보에서 사용할 온프레미스 대상 그룹 ARN 접미사"
  value       = module.alb.onprem_target_group_arn_suffix
}

output "eks_target_group_arn_suffix" {
  description = "운영 경보에서 사용할 EKS 대상 그룹 ARN 접미사"
  value       = module.alb.eks_target_group_arn_suffix
}