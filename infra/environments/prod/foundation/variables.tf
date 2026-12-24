## variables.tf
# 변수 정의

variable "region" {
  type    = string
  default = "ap-northeast-2"
}

variable "owner" {
  type = string

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "owner 는 소문자 3자 + 숫자 2자리 (예: kdh01 · cld00)."
  }
}

variable "team_name" {
  type        = string
  default     = "team02"
  description = "PROJECT 3 팀 이름"
}

variable "team_number" {
  type        = string
  default     = "32"
  description = "PROJECT 3 팀 번호 — 태그 값이므로 문자열"
}

variable "project" {
  type        = string
  default     = "pickoff"
  description = "프로젝트 이름"
}

variable "environment" {
  type    = string
  default = "prod"
}

variable "app_name" {
  type        = string
  default     = "pickoff"
  description = "앱 이름"
}

variable "github_owner_name" {
  type        = string
  default     = "<github_org>"
  description = "GitHub Organization Name for OIDC condition"
}

variable "github_owner_id" {
  type        = string
  description = "GitHub Organization's Owner ID for OIDC condition"
}

variable "app_repo_name" {
  type        = string
  default     = "project3-team02-pickoff-app"
  description = "GitHub Application repository name for OIDC condition"
}

variable "app_repo_id" {
  type        = string
  description = "GitHub Application repository unique ID for OIDC condition"
}

variable "domain_name" {
  type        = string
  default     = "<base_domain>"
  description = "Base domain name"
}