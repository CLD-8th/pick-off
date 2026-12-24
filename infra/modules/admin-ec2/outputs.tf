output "instance_id" {
  description = "Session Manager 대상 — aws ssm start-session --target"
  value       = aws_instance.this.id
}

output "role_arn" {
  description = "Access Entry 의 principal_arn"
  value       = aws_iam_role.this.arn
}

output "role_name" {
  value = aws_iam_role.this.name
}
