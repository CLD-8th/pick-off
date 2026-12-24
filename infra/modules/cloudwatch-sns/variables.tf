variable "name_prefix" {
  type        = string
  description = "경보와 SNS 토픽에 사용할 팀 및 환경 접두사"
  nullable    = false

  validation {
    condition     = can(regex("^team[0-9]{2}-prod$", var.name_prefix))
    error_message = "name_prefix는 teamNN-prod 형식이어야 합니다."
  }
}

variable "account_id" {
  type        = string
  description = "CloudWatch 경보가 속한 AWS 계정 ID"
  nullable    = false

  validation {
    condition     = can(regex("^[0-9]{12}$", var.account_id))
    error_message = "account_id는 12자리 AWS 계정 ID여야 합니다."
  }
}

variable "partition" {
  type        = string
  description = "CloudWatch 경보 ARN에 사용할 AWS 파티션"
  nullable    = false
}

variable "region" {
  type        = string
  description = "CloudWatch 경보 ARN에 사용할 AWS provider 리전"
  nullable    = false
}

variable "load_balancer_arn_suffix" {
  type        = string
  description = "CloudWatch LoadBalancer 차원에 사용할 ALB ARN 접미사"
  nullable    = false

  validation {
    condition     = can(regex("^app/[^/]+/[^/]+$", var.load_balancer_arn_suffix))
    error_message = "load_balancer_arn_suffix는 app/<이름>/<ID> 형식이어야 합니다."
  }
}

variable "onprem_target_group_arn_suffix" {
  type        = string
  description = "CloudWatch TargetGroup 차원에 사용할 온프레미스 대상 그룹 ARN 접미사"
  nullable    = false

  validation {
    condition     = can(regex("^targetgroup/[^/]+/[^/]+$", var.onprem_target_group_arn_suffix))
    error_message = "onprem_target_group_arn_suffix는 targetgroup/<이름>/<ID> 형식이어야 합니다."
  }
}

variable "slow_threshold_seconds" {
  type        = number
  description = "온프레미스 p95 응답 지연 경보의 초 단위 임계값"
  nullable    = false

  validation {
    condition     = var.slow_threshold_seconds > 0
    error_message = "slow_threshold_seconds는 0보다 커야 합니다."
  }
}

variable "slow_datapoints_to_alarm" {
  type        = number
  description = "3개 평가 구간 중 Slow 임계값을 초과해야 하는 구간 수"
  nullable    = false

  validation {
    condition     = contains([1, 2, 3], var.slow_datapoints_to_alarm)
    error_message = "slow_datapoints_to_alarm은 1부터 3 사이의 정수여야 합니다."
  }
}

variable "slow_recovery_threshold_seconds" {
  type        = number
  description = "온프레미스 지연 복귀를 판정할 p95 응답시간 상한 (초)"
  nullable    = false

  validation {
    condition     = var.slow_recovery_threshold_seconds > 0 && var.slow_recovery_threshold_seconds < var.slow_threshold_seconds
    error_message = "slow_recovery_threshold_seconds는 0보다 크고 slow_threshold_seconds보다 작아야 합니다."
  }
}

variable "slow_recovery_datapoints_to_alarm" {
  type        = number
  description = "10개 평가 구간 중 Slow 복귀 기준을 충족해야 하는 구간 수"
  nullable    = false

  validation {
    condition     = contains(range(1, 11), var.slow_recovery_datapoints_to_alarm)
    error_message = "slow_recovery_datapoints_to_alarm은 1부터 10 사이의 정수여야 합니다."
  }
}
