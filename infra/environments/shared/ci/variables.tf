variable "owner" {
  type        = string
  description = "CI IAM 역할 담당자 ID"

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "owner는 소문자 3자와 숫자 2자리여야 합니다."
  }
}

variable "team_number" {
  type = string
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
  type = string
}

variable "github_owner_id" {
  type        = string
  description = "<github_org> GitHub 조직의 숫자 ID"
}

variable "state_bucket" {
  type        = string
  description = "Terraform plan이 읽을 상태 버킷 이름"
}
