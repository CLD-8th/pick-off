## main.tf
# ECR 모듈 호출
# ACM 인증서 모듈 호출
# Secrets Manager 비밀 모듈 호출

# Route 53 호스팅 영역 조회
data "aws_route53_zone" "main" {
  name         = var.domain_name
  private_zone = false
}

locals {
  subdomain = "${var.project}.${var.domain_name}"
}

# ECR 모듈 호출
module "ecr" {
  source = "../../../modules/ecr"

  team_name         = var.team_name
  app_name          = var.app_name
  environment       = var.environment
  github_owner_name = var.github_owner_name
  github_owner_id   = var.github_owner_id
  app_repo_name     = var.app_repo_name
  app_repo_id       = var.app_repo_id
}

# 서울 리전 인증서 (ALB용)
module "alb_acm" {
  source = "../../../modules/acm"

  domain_name    = var.domain_name
  subdomain_name = local.subdomain
  zone_id        = data.aws_route53_zone.main.zone_id
}

# 버지니아 리전 인증서 (CloudFront용)
module "cloudfront_acm" {
  source = "../../../modules/acm"

  providers = {
    aws = aws.us-east-1
  }

  domain_name    = var.domain_name
  subdomain_name = local.subdomain
  zone_id        = data.aws_route53_zone.main.zone_id
}

# Secrets Manager 비밀 모듈 호출 — 값은 콘솔에서 입력
module "secrets" {
  source = "../../../modules/secrets-manager"

  name_prefix = "${var.team_name}/${var.environment}"

  secrets = {
    # 앱 비밀 값 — JSON 키를 환경 변수 이름과 동일하게 입력
    # GOOGLE_CLIENT_ID · GOOGLE_CLIENT_SECRET · KAKAO_REST_API_KEY · KAKAO_CLIENT_SECRET · INTERNAL_PROBE_TOKEN · STATPAL_ACCESS_KEY
    "pickoff-app" = {
      description = "Pick-Off app secrets (OAuth, internal token, StatPal key) - synced by ESO"
    }
    # Slack Webhook — 값 형식: {"url": "https://hooks.slack.com/services/..."}
    # 경보 알림 채널 — Alertmanager(ESO로 동기화)
    "slack-webhook-alerts" = {
      description = "Slack incoming webhook URL for alert notifications"
    }
    # 배포 및 전환 알림 채널
    "slack-webhook-deploy" = {
      description = "Slack incoming webhook URL for deployment and traffic switch notifications"
    }
  }
}