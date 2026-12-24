output "tfplan_role_arn" {
  description = "GitHub 저장소 변수 AWS_TFPLAN_ROLE_ARN 에 등록할 값"
  value       = aws_iam_role.tfplan.arn
}
