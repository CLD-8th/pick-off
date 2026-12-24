variable "team_number" {
  type        = string
  description = "Team 태그에 사용할 프로젝트 팀 번호"
  default     = "32"
  nullable    = false
}

variable "project" {
  type        = string
  description = "Project 태그에 사용할 프로젝트 이름"
  default     = "pickoff"
  nullable    = false
}

variable "environment" {
  type        = string
  description = "Environment 태그에 사용할 환경 이름"
  default     = "prod"
  nullable    = false
}

variable "owner" {
  type        = string
  description = "Alert Root 담당자 학생 ID"
  nullable    = false

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "owner는 소문자 3자리와 숫자 2자리로 구성된 학생 ID여야 합니다."
  }
}

variable "emergency_emails" {
  description = "비상 경보를 수신할 담당자별 이메일 주소"
  type        = map(string)
  sensitive   = true
  nullable    = false
  validation {
    condition     = length(var.emergency_emails) > 0
    error_message = "비상 경보 수신 이메일을 최소 1개 이상 설정해야 합니다."
  }
}