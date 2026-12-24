## variables.tf
# 변수 정의

variable "team_name" {
  type        = string
  description = "PROJECT 3 팀 이름 - team0N 형태"
}

variable "environment" {
  type = string
}

variable "vpc_cidr" {
  type        = string
  description = "VPC CIDR — 기존 VPC 와 겹치지 않는 /16"

  validation {
    condition     = can(cidrnetmask(var.vpc_cidr)) && endswith(var.vpc_cidr, "/16")
    error_message = "vpc_cidr 는 /16 이어야 함 (예: 10.101.0.0/16)."
  }
}

variable "azs" {
  type        = list(string)
  description = "가용 영역 두 개 — 순서가 서브넷 접미(a · c)와 번호를 정함"
  default     = ["ap-northeast-2a", "ap-northeast-2c"]
}

variable "enable_nat" {
  type        = bool
  description = "NAT 게이트웨이 생성 여부 — false 면 프라이빗 서브넷의 0.0.0.0/0 경로가 없음(실습 시간 외 축소)"
  default     = true
}

variable "single_nat" {
  type        = bool
  description = "true 면 NAT 하나(public-a) · false 면 AZ 마다 하나"
  default     = true
}

variable "cluster_name" {
  type        = string
  description = "EKS 클러스터 이름 — 서브넷의 kubernetes.io/cluster/<이름> 태그 값"
}