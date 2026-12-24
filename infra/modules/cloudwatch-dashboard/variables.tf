variable "name" {
  type        = string
  description = "호출하는 루트에서 정한 CloudWatch 대시보드 이름"
  nullable    = false
}

variable "region" {
  type        = string
  description = "대시보드에 표시할 CloudWatch 지표의 AWS 리전"
  nullable    = false
}

variable "load_balancer_arn_suffix" {
  type        = string
  description = "CloudWatch LoadBalancer 차원에 사용할 ALB ARN 접미사"
  nullable    = false
}

variable "onprem_target_group_arn_suffix" {
  type        = string
  description = "CloudWatch TargetGroup 차원에 사용할 온프레미스 대상 그룹 ARN 접미사"
  nullable    = false
}

variable "eks_target_group_arn_suffix" {
  type        = string
  description = "CloudWatch TargetGroup 차원에 사용할 EKS 대상 그룹 ARN 접미사"
  nullable    = false
}

variable "rds_identifier" {
  type        = string
  description = "CloudWatch DBInstanceIdentifier 차원에 사용할 RDS DB 인스턴스 식별자"
  nullable    = false
}

variable "valkey_cache_cluster_ids" {
  type        = set(string)
  description = "CloudWatch CacheClusterId 차원에 사용할 Valkey 복제 그룹의 멤버 ID"
  nullable    = false
}
