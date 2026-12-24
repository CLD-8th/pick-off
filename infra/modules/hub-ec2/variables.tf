variable "name_prefix" {
  type        = string
  description = "허브와 IAM 리소스에 사용할 팀 및 환경 접두사"
  nullable    = false

  validation {
    condition     = can(regex("^team[0-9]{2}-prod$", var.name_prefix))
    error_message = "name_prefix는 teamNN-prod 형식이어야 합니다."
  }
}

variable "vpc_id" {
  type        = string
  description = "허브 보안 그룹을 만들 팀 VPC ID"
  nullable    = false
}

variable "subnet_id" {
  type        = string
  description = "hybrid 루트에서 선택한 ap-northeast-2a 퍼블릭 서브넷 ID"
  nullable    = false
}

variable "permissions_boundary_arn" {
  type        = string
  description = "교육 계정에서 제공하는 <permissions_boundary> IAM 정책 ARN"
  nullable    = false

  validation {
    condition     = can(regex("^arn:aws:iam::[0-9]{12}:policy/<permissions_boundary>$", var.permissions_boundary_arn))
    error_message = "permissions_boundary_arn에는 교육 계정의 <permissions_boundary> 정책 ARN을 지정해야 합니다."
  }
}

variable "instance_type" {
  type        = string
  description = "허브 EC2 타입. 선택한 Ubuntu AMI의 CPU 아키텍처와 일치해야 한다."
  default     = "t3.micro"
  nullable    = false
}

variable "ami_ssm_parameter_name" {
  type        = string
  description = "Ubuntu Server AMI ID를 제공하는 Canonical 공개 SSM 파라미터 이름"
  default     = "/aws/service/canonical/ubuntu/server/24.04/stable/current/amd64/hvm/ebs-gp3/ami-id"
  nullable    = false

  validation {
    condition     = startswith(var.ami_ssm_parameter_name, "/aws/service/canonical/ubuntu/server/") && endswith(var.ami_ssm_parameter_name, "/ami-id")
    error_message = "ami_ssm_parameter_name에는 Canonical의 공개 Ubuntu Server AMI 파라미터를 지정해야 합니다."
  }
}

variable "wireguard_port" {
  type        = number
  description = "허브 WireGuard 서비스의 UDP 수신 포트"
  default     = 51820
  nullable    = false

  validation {
    condition     = var.wireguard_port >= 1 && var.wireguard_port <= 65535 && var.wireguard_port == floor(var.wireguard_port)
    error_message = "wireguard_port는 1에서 65535 사이의 정수여야 합니다."
  }
}

variable "wireguard_source_cidrs" {
  type        = map(string)
  description = "출발지의 고정 이름을 키로, WireGuard 핸드셰이크를 시작하는 온프레미스의 공인 IPv4 CIDR을 값으로 지정"
  sensitive   = true
  nullable    = false

  validation {
    condition = length(var.wireguard_source_cidrs) > 0 && alltrue([
      for cidr in values(var.wireguard_source_cidrs) : can(cidrnetmask(cidr))
    ])
    error_message = "wireguard_source_cidrs에는 유효한 IPv4 CIDR을 하나 이상 지정해야 합니다."
  }
}

variable "route_table_ids" {
  type        = set(string)
  description = "터널 경로를 추가할 ALB 퍼블릭 및 RDS·Valkey 격리 서브넷의 라우팅 테이블 ID 집합"
  nullable    = false

  validation {
    condition     = length(var.route_table_ids) > 0
    error_message = "route_table_ids에는 터널 왕복 경로를 추가할 라우팅 테이블 ID가 하나 이상 필요합니다."
  }
}

variable "tunnel_cidr" {
  type        = string
  description = "허브로 라우팅할 WireGuard IPv4 대역"
  sensitive   = true
  nullable    = false

  validation {
    condition     = can(cidrnetmask(var.tunnel_cidr))
    error_message = "tunnel_cidr에는 유효한 IPv4 CIDR을 지정해야 합니다."
  }
}

variable "db_security_group_id" {
  type        = string
  description = "RDS MySQL에 연결된 보안 그룹 ID"
  nullable    = false
}

variable "cache_security_group_id" {
  type        = string
  description = "ElastiCache Valkey에 연결된 보안 그룹 ID"
  nullable    = false
}

variable "worker_tunnel_cidrs" {
  type        = map(string)
  description = "고정 워커 이름과 RDS·Valkey 접근을 허용할 WireGuard IPv4 주소 (/32)"
  sensitive   = true
  nullable    = false

  validation {
    condition = length(var.worker_tunnel_cidrs) > 0 && alltrue([
      for cidr in values(var.worker_tunnel_cidrs) : try(cidrnetmask(cidr) == "255.255.255.255", false)
    ])
    error_message = "worker_tunnel_cidrs에는 워커의 IPv4 /32 CIDR을 하나 이상 지정해야 합니다."
  }
}
