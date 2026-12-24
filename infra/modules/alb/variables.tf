variable "name_prefix" {
  type        = string
  description = "ALB와 대상 그룹에 사용할 팀 및 환경 접두사"
  nullable    = false

  validation {
    condition     = can(regex("^team[0-9]{2}-prod$", var.name_prefix))
    error_message = "name_prefix는 teamNN-prod 형식이어야 합니다."
  }
}

variable "vpc_id" {
  type        = string
  description = "ALB와 두 대상 그룹이 속한 VPC ID"
  nullable    = false
}

variable "vpc_cidr" {
  type        = string
  description = "EKS Pod로 향하는 ALB 트래픽에 허용할 VPC IPv4 대역"
  nullable    = false
}

variable "public_subnet_ids" {
  type        = set(string)
  description = "서로 다른 가용 영역에 있는 ALB용 퍼블릭 서브넷 ID"
  nullable    = false

  validation {
    condition     = length(var.public_subnet_ids) >= 2
    error_message = "ALB에 퍼블릭 서브넷 ID를 두 개 이상 지정해야 합니다."
  }
}

variable "certificate_arn" {
  type        = string
  description = "서울 리전에 검증된 ALB HTTPS용 ACM 인증서 ARN"
  nullable    = false
}

variable "service_hostname" {
  type        = string
  description = "HTTPS 리스너가 두 대상 그룹으로 전달할 서비스 호스트 이름"
  nullable    = false
}

variable "hub_security_group_id" {
  type        = string
  description = "ALB 출발 NodePort 트래픽을 허용할 WireGuard 허브 보안 그룹 ID"
  nullable    = false
}

variable "worker_tunnel_cidrs" {
  type        = map(string)
  description = "고정 워커 이름과 온프레미스 대상 그룹에 등록할 WireGuard IPv4 주소 (/32)"
  sensitive   = true
  nullable    = false

  validation {
    condition = length(var.worker_tunnel_cidrs) > 0 && alltrue([
      for cidr in values(var.worker_tunnel_cidrs) : try(cidrnetmask(cidr) == "255.255.255.255", false)
    ])
    error_message = "worker_tunnel_cidrs에는 워커의 IPv4 /32 CIDR을 하나 이상 지정해야 합니다."
  }
}
