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
  default = "shared"
}

variable "bucket_date" {
  type    = string
  default = "20261201"
}

variable "team_members" {
  type    = list(string)
  default = ["kdh01", "lji15", "jhy19", "cms20"]
}

variable "admin_users" {
  type    = list(string)
  default = ["inst01", "fac01"]
}