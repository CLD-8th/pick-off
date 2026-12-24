## outputs.tf
# Output 정의

# ECR 레포지토리 URL
output "ecr_repository_url" {
  value       = aws_ecr_repository.app.repository_url
  description = "The URL of the created ECR repository"
}

# ECR 레포지토리 ARN
output "ecr_repository_arn" {
  value       = aws_ecr_repository.app.arn
  description = "The ARN of the created ECR repository"
}

# GitHub Actions 역할 ARN - ECR 이미지 푸시 권한
output "gha_ecr_role_arn" {
  value       = aws_iam_role.gha_ecr_push.arn
  description = "The ARN of the GitHub Actions ECR push IAM role"
}