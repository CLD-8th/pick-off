## variables.tf
# 변수 정의

variable "project" {
  type        = string
  description = "프로젝트 이름"
}

variable "team_name" {
  type        = string
  description = "PROJECT 3 팀 이름"
}

variable "environment" {
  type = string
}

variable "domain_name" {
  type        = string
  description = "Base domain name (e.g., <base_domain>)"
}

variable "static_bucket_date" {
  type = string
}

variable "foundation_cloudfront_certificate_arn" {
  type        = string
  description = "Foundation State에서 가져온 CloudFront용 ACM 인증서 ARN"
}

variable "alb_dns_name" {
  type        = string
  description = "ALB DNS 이름"
}

variable "alb_zone_id" {
  type        = string
  description = "ALB Zone ID"
}