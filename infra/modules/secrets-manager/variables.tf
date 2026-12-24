## variables.tf
# 변수 정의

variable "name_prefix" {
  type        = string
  description = "비밀 이름 접두사 (예: team02/prod) — 최종 이름은 <name_prefix>/<secrets의 키>"
}

variable "secrets" {
  type = map(object({
    description = string
  }))
  description = "생성할 비밀 목록 — 키는 비밀 이름의 마지막 부분"
}

variable "recovery_window_in_days" {
  type        = number
  default     = 7
  description = "삭제 후 복구 대기 기간(일) — 0이면 즉시 삭제(복구 불가), 7~30이면 기간 동안 같은 이름으로 재생성 불가"

  validation {
    condition     = var.recovery_window_in_days == 0 || (var.recovery_window_in_days >= 7 && var.recovery_window_in_days <= 30)
    error_message = "recovery_window_in_days 는 0 또는 7~30 사이여야 합니다."
  }
}
