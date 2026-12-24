## outputs.tf
# Output 정의

# ECR 레포지토리 URL
output "ecr_repository_url" {
  value       = module.ecr.ecr_repository_url
  description = "The URL of the created ECR repository"
}

# ECR 레포지토리 ARN
output "ecr_repository_arn" {
  value       = module.ecr.ecr_repository_arn
  description = "The ARN of the created ECR repository"
}

# GitHub Actions 역할 ARN - ECR 이미지 푸시 권한
output "gha_ecr_role_arn" {
  value       = module.ecr.gha_ecr_role_arn
  description = "The ARN of the GitHub Actions ECR push IAM role"
}

# ALB 인증서 ARN
output "alb_certificate_arn" {
  value       = module.alb_acm.certificate_arn
  description = "ACM certificate ARN for ALB (Seoul region)"
}

# CloudFront 인증서 ARN
output "cloudfront_certificate_arn" {
  value       = module.cloudfront_acm.certificate_arn
  description = "ACM certificate ARN for CloudFront (Virginia region)"
}

# 앱 비밀 ARN — eks 루트의 ESO 역할 정책에서 참조
output "app_secret_arn" {
  value       = module.secrets.secret_arns["pickoff-app"]
  description = "ARN of the Pick-Off app secret (team02/prod/pickoff-app)"
}

# Slack 경보 알림 Webhook 비밀 ARN — eks 루트의 ESO 역할 정책에서 참조
output "slack_alerts_secret_arn" {
  value       = module.secrets.secret_arns["slack-webhook-alerts"]
  description = "ARN of the Slack alerts webhook secret (team02/prod/slack-webhook-alerts)"
}

# Slack 배포 및 전환 알림 Webhook 비밀 ARN
output "slack_deploy_secret_arn" {
  value       = module.secrets.secret_arns["slack-webhook-deploy"]
  description = "ARN of the Slack deployment and switch webhook secret (team02/prod/slack-webhook-deploy)"
}