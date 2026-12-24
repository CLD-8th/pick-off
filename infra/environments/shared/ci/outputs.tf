output "tfplan_role_arn" {
  description = "GitHub 저장소 변수 AWS_TFPLAN_ROLE_ARN에 등록할 값"
  value       = module.plan_ci_iam.tfplan_role_arn
}
