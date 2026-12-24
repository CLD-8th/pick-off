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

variable "vpc_cidr" {
  type        = string
  description = "기존 VPC 와 겹치지 않는 /16"
}

variable "enable_nat" {
  type        = bool
  description = "NAT 생성 여부"
  default     = true
}

variable "single_nat" {
  type        = bool
  description = "True - 단일 NAT / False - AZ별 NAT"
  default     = true
}

variable "onprem_cidrs" {
  description = "격리 서브넷에 접속하는 온프레미스 대역 (WireGuard 터널 대역)"
  type        = map(string)
  default     = {}
}
