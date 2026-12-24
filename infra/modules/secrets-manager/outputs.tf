## outputs.tf
# Output 정의

# 비밀 ARN — 키: secrets 변수의 키
output "secret_arns" {
  value       = { for k, s in aws_secretsmanager_secret.this : k => s.arn }
  description = "Map of secret key to secret ARN"
}

# 비밀 이름 — 키: secrets 변수의 키
output "secret_names" {
  value       = { for k, s in aws_secretsmanager_secret.this : k => s.name }
  description = "Map of secret key to secret name"
}
