## variables.tf
# 변수 정의

variable "team_name" {
  type        = string
  description = "PROJECT 3 팀 이름 - team0N 형태"
}

variable "app_name" {
  type        = string
  description = "PROJECT 3 앱 이름"
}

variable "environment" {
  type = string
}

variable "github_owner_name" {
  type        = string
  description = "GitHub Organization Name for OIDC condition"
}

variable "github_owner_id" {
  type        = string
  description = "GitHub Organization's Owner ID for OIDC condition"
}

variable "app_repo_name" {
  type        = string
  description = "GitHub Application repository name for OIDC condition"
}

variable "app_repo_id" {
  type        = string
  description = "GitHub Application repository unique ID for OIDC condition"
}