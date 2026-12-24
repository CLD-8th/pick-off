variable "owner" {
  type = string

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "student_id 는 소문자 3자 + 숫자 2자리 (예: lji15)."
  }
}

variable "team_number" {
  type = string
}

variable "environment" {
  type    = string
  default = "prod"
}

variable "team_name" {
  type    = string
  default = "team02"
}

variable "project" {
  type    = string
  default = "pickoff"
}

variable "region" {
  type    = string
  default = "ap-northeast-2"
}

variable "github_id" {
  type        = string
  description = "GitHub 사용자 이름 — 대소문자 그대로 (OIDC sub 와 글자 단위로 비교)"
}

variable "github_owner_id" {
  type        = string
  description = "GitHub 사용자의 숫자 ID — api.github.com/users/<github_id> 의 id"
}

variable "state_bucket" {
  type        = string
  description = "state 버킷 — plan 이 읽을 곳 (backend.tf 와 같은 값)"
}
