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
  description = "AWS ARN Partition"
  type        = string
}

variable "owner" {
  description = "Alert 담당자 ID"
  type        = string
  nullable    = false

  validation {
    condition     = can(regex("^[a-z]{3}[0-9]{2}$", var.owner))
    error_message = "owner는 소문자 3자리와 숫자 2자리로 구성된 학생 ID여야 합니다."
  }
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

variable "eks_target_group_arn_suffix" {
  type        = string
  description = "CloudWatch TargetGroup 차원에 사용할 EKS 대상 그룹 ARN 접미사"
  nullable    = false

  validation {
    condition     = can(regex("^targetgroup/[^/]+/[^/]+$", var.eks_target_group_arn_suffix))
    error_message = "eks_target_group_arn_suffix는 targetgroup/<이름>/<ID> 형식이어야 합니다."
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

variable "switch_lambda_function_name" {
  description = "가중치 변경 Lambda의 함수 이름"
  type        = string
}

variable "rds_identifier" {
  description = "CloudWatch 지표 조회에 사용할 RDS DB 인스턴스 식별자"
  type        = string
}

variable "permissions_boundary_arn" {
  description = "IAM Role에 적용할 권한 경계 정책 ARN"
  type        = string
}

variable "slack_alerts_secret_arn" {
  description = "운영 경보용 Slack Webhook Secret ARN"
  type        = string
}

variable "emergency_emails" {
  description = "알림 Lambda 장애 시 비상 경보 수신 이메일 목록"
  type        = map(string)
  sensitive   = true
  nullable    = false
}