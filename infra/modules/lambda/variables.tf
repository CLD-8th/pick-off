variable "name_prefix" {
  type        = string
  description = "전환 함수와 관련 AWS 리소스에 사용할 팀 및 환경 접두사"
  nullable    = false
}

variable "account_id" {
  type        = string
  description = "SNS 및 Scheduler 호출을 허용할 AWS 계정 ID"
  nullable    = false
}

variable "partition" {
  type        = string
  description = "빅매치 일정 ARN에 사용할 AWS 파티션"
  nullable    = false
}

variable "region" {
  type        = string
  description = "빅매치 Scheduler 일정이 등록되는 AWS 리전"
  nullable    = false
}

variable "permissions_boundary_arn" {
  type        = string
  description = "Lambda, Scheduler 및 빅매치 앱 역할에 적용할 <permissions_boundary> 권한 경계 ARN"
  nullable    = false
}

variable "listener_rule_arn" {
  type        = string
  description = "가중치를 변경할 ALB 리스너 규칙 ARN"
  nullable    = false
}

variable "onprem_target_group_arn" {
  type        = string
  description = "온프레미스 대상 그룹 ARN"
  nullable    = false
}

variable "eks_target_group_arn" {
  type        = string
  description = "EKS 대상 그룹 ARN"
  nullable    = false
}

variable "topic_arn" {
  type        = string
  description = "온프레미스 경보를 전달하는 SNS 토픽 ARN"
  nullable    = false
}

variable "alarm_arns" {
  type        = set(string)
  description = "Lambda가 조회할 전환·복귀 경보 ARN"
  nullable    = false
}

variable "slack_webhook_secret_arn" {
  type        = string
  description = "배포 알림용 Slack 웹훅의 Secrets Manager ARN"
  nullable    = false
}

variable "alarm_names" {
  type = object({
    slow          = string
    down          = string
    slow_recovery = string
    down_recovery = string
  })
  description = "온프레미스 Slow·Down 감지와 복귀 경보 이름"
  nullable    = false
}

variable "big_match_app" {
  type = object({
    cluster_name    = string
    namespace       = string
    service_account = string
  })
  description = "빅매치 예약을 등록하는 EKS 앱의 Pod Identity 연결 대상"
  nullable    = false
}
